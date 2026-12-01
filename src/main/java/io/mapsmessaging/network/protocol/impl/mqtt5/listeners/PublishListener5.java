/*
 *
 *  Copyright [ 2020 - 2024 ] Matthew Buckton
 *  Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 *
 *  Licensed under the Apache License, Version 2.0 with the Commons Clause
 *  (the "License"); you may not use this file except in compliance with the License.
 *  You may obtain a copy of the License at:
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *      https://commonsclause.com/
 *
 *  Unless required by applicable law or agreed to in writing, software
 *  distributed under the License is distributed on an "AS IS" BASIS,
 *  WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *  See the License for the specific language governing permissions and
 *  limitations under the License.
 */

package io.mapsmessaging.network.protocol.impl.mqtt5.listeners;

import io.mapsmessaging.api.*;
import io.mapsmessaging.api.features.DestinationMode;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.Priority;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.api.message.TypedData;
import io.mapsmessaging.api.transformers.ParsedMessage;
import io.mapsmessaging.engine.destination.MessageOverrides;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MalformedException;
import io.mapsmessaging.network.protocol.impl.mqtt5.MQTT5Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt5.TopicAliasMapping;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.*;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.*;
import io.mapsmessaging.network.protocol.transformation.ProtocolMessageTransformation;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import lombok.SneakyThrows;

import java.io.IOException;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

public class PublishListener5 extends PacketListener5 {

  public static Message createMessage(String sessionId, Collection<MessageProperty> properties, Priority priority, boolean isRetain, byte[] payload, QualityOfService qos,
      ProtocolMessageTransformation transformation, Protocol protocol)  {
    HashMap<String, String> meta = new LinkedHashMap<>();
    meta.put("protocol", "MQTT");
    meta.put("version", "5");
    meta.put("sessionId", sessionId);
    meta.put("time_ms", "" + System.currentTimeMillis());

    MessageBuilder mb = new MessageBuilder();
    mb.setPriority(priority)
        .setRetain(isRetain)
        .setOpaqueData(payload)
        .setMeta(meta)
        .setQoS(qos)
        .storeOffline(qos.isStoreOffLine());

    HashMap<String, TypedData> dataHashMap = new LinkedHashMap<>();
    for (MessageProperty property : properties) {
      switch (property.getId()) {
        case MessagePropertyFactory.PAYLOAD_FORMAT_INDICATOR:
          mb.setPayloadIndicator(((PayloadFormatIndicator) property).getPayloadFormatIndicator());
          break;

        case MessagePropertyFactory.MESSAGE_EXPIRY_INTERVAL:
          mb.setMessageExpiryInterval(
              ((MessageExpiryInterval) property).getMessageExpiryInterval(), TimeUnit.SECONDS);
          break;

        case MessagePropertyFactory.CONTENT_TYPE:
          mb.setContentType(((ContentType) property).getContentType());
          break;

        case MessagePropertyFactory.CORRELATION_DATA:
          mb.setCorrelationData(((CorrelationData) property).getCorrelationData());
          break;

        case MessagePropertyFactory.USER_PROPERTY:
          UserProperty property1 = (UserProperty) property;
          dataHashMap.put(
              property1.getUserPropertyName(), new TypedData(property1.getUserPropertyValue()));
          break;

        case MessagePropertyFactory.RESPONSE_TOPIC:
          ResponseTopic responseTopic = (ResponseTopic) property;
          mb.setResponseTopic(responseTopic.getResponseTopicString());
          break;

        default:
          break; // Nothing to do, it might be that the properties are inside a different packet
      }
    }
    mb.setDataMap(dataHashMap).build();
    return  MessageOverrides.createMessageBuilder(protocol.getProtocolConfig().getMessageDefaults(), mb).build();
  }

  // unfortunately MQTT publishing has a large number of permutations and exceeds the base limit
  @SneakyThrows
  @java.lang.SuppressWarnings("squid:S3776")
  @Override
  public MQTTPacket5 handlePacket(MQTTPacket5 mqttPacket, Session session, EndPoint endPoint, Protocol protocol) throws MalformedException {
    Publish5 publish = (Publish5) mqttPacket;
    if (!endPoint.isClient()
        && publish.getProperties().get(MessagePropertyFactory.SUBSCRIPTION_IDENTIFIER) != null) {
      // MQTT-3.3.4-6: Subscription Identifier is server-to-client PUBLISH only.
      // Keep the property legal when this instance is acting as an MQTT client.
      ((MQTT5Protocol) protocol).setClosing(true);
      Disconnect5 error = new Disconnect5(StatusCode.PROTOCOL_ERROR);
      error.setCallback(() -> SimpleTaskScheduler.getInstance().schedule(() -> {
        try {
          protocol.close();
        } catch (IOException e) {
          logger.log(ServerLogMessages.END_POINT_CLOSE_EXCEPTION, e);
        }
      }, 100, TimeUnit.MILLISECONDS));
      return error;
    }
    PublishMonitorPacket5 response = null;
    if (publish.getQos().equals(QualityOfService.AT_LEAST_ONCE)) {
      response = new PubAck5(publish.getPacketId(), StatusCode.SUCCESS);
    } else if (publish.getQos().equals(QualityOfService.EXACTLY_ONCE)) {
      response = new PubRec5(publish.getPacketId());
    }
    if (response != null) {
      List<Long> outstanding = ((MQTT5Protocol) protocol).getClientOutstanding();
      int pending = outstanding.size() + ((MQTT5Protocol) protocol).getPendingInboundQos1();
      boolean duplicate = response instanceof PubRec5 && (outstanding.contains((long) publish.getPacketId()) || session.hasInboundTransaction(publish.getPacketId()));
      if (!duplicate && pending >= ((MQTT5Protocol) protocol).getServerReceiveMaximum()) {
        logger.log(ServerLogMessages.MQTT5_EXCEED_MAXIMUM, pending, ((MQTT5Protocol) protocol).getServerReceiveMaximum());
        ((MQTT5Protocol) protocol).setClosing(true);
        Disconnect5 disconnect5 = new Disconnect5(StatusCode.RECEIVE_MAXIMUM_EXCEEDED);
        disconnect5.setCallback(() -> SimpleTaskScheduler.getInstance().schedule(() -> {
          try {
            protocol.close();
          } catch (IOException e) {
            // Ignore, we are in an error state now
          }
        }, 100, TimeUnit.MILLISECONDS));
        return disconnect5;
      }
      if (publish.getQos().equals(QualityOfService.EXACTLY_ONCE)) {
        if (!outstanding.contains((long) publish.getPacketId())) {
          outstanding.add((long) publish.getPacketId());
        }
      }
    }

    if (!publish.getDestinationName().startsWith("$") || publish.getDestinationName().toLowerCase().startsWith(DestinationMode.SCHEMA.getNamespace())) {
      TopicAliasMapping topicAliasMapping = ((MQTT5Protocol) protocol).getClientTopicAliasMapping();
      String destinationName = publish.getDestinationName();
      if (destinationName.isEmpty()) {
        for (MessageProperty property : publish.getProperties().values()) {
          if (property.getId() == MessagePropertyFactory.TOPIC_ALIAS) {
            TopicAlias topicAlias = (TopicAlias) property;
            destinationName = topicAliasMapping.find(topicAlias.getTopicAlias());
            publish.getProperties().remove(topicAlias); // Processed need to remove it
            break;
          }
        }
        if (destinationName == null) {
          Disconnect5 disconnect5 = new Disconnect5(StatusCode.TOPIC_ALIAS_INVALID);
          disconnect5.setCallback(() -> SimpleTaskScheduler.getInstance().schedule(() -> {
            try {
              protocol.close();
            } catch (IOException e) {
              // we are in the midst of a close, more on
            }
          }, 100, TimeUnit.MILLISECONDS));
          ((MQTT5Protocol) protocol).setClosing(true);
          return disconnect5;
        }
      } else {
        for (MessageProperty property : publish.getProperties().values()) {
          if (property.getId() == MessagePropertyFactory.TOPIC_ALIAS) {
            TopicAlias topicAlias = (TopicAlias) property;
            if (!topicAliasMapping.add(destinationName, topicAlias)) {
              Disconnect5 disconnect5 = new Disconnect5(StatusCode.TOPIC_ALIAS_INVALID);
              disconnect5.setCallback(() -> SimpleTaskScheduler.getInstance().schedule(() -> {
                try {
                  protocol.close();
                } catch (IOException e) {
                  // we are in the midst of a close, more on
                }
              }, 100, TimeUnit.MILLISECONDS));
              ((MQTT5Protocol) protocol).setClosing(true);
              return disconnect5;
            }
            publish.getProperties().remove(topicAlias); // Processed need to remove it
            break;
          }
        }
      }

      String duplicateReport = publish.getProperties().getDuplicateReport();
      if (!duplicateReport.isEmpty()) {
        logger.log(ServerLogMessages.MQTT5_DUPLICATE_PROPERTIES_DETECTED, duplicateReport);
      }
      if (response instanceof PubRec5) {
        CompletableFuture<?> existing = session.getInboundPreparation(publish.getPacketId());
        if (existing != null) {
          sendPreparedResponse(existing, session, (MQTT5Protocol) protocol, response, endPoint);
          return null;
        }
      }
      String lookup = protocol.parseForLookup(destinationName);
      if(lookup.startsWith("$") && !publish.getDestinationName().toLowerCase().startsWith("$schema")){
        return completeImmediateResponse((MQTT5Protocol) protocol, session, response);
      }
      try {
        Message message =
            createMessage(
                session.getName(),
                publish.getProperties().values(),
                publish.getPriority(),
                publish.isRetain(),
                publish.getPayload(),
                publish.getQos(),
                protocol.getProtocolMessageTransformation(),
                protocol);
        ParsedMessage parsed = protocol.parseInboundMessage(destinationName, message);
        int sent = 0;
        if(parsed != null){
          lookup = parsed.getDestinationName();
          message = parsed.getMessage();
          Destination destination = session.findDestination(lookup, DestinationType.TOPIC).get();
          if (destination != null) {
            if (publish.getQos().equals(QualityOfService.EXACTLY_ONCE)) {
              sendPreparedResponse(session.prepareInboundTransaction(publish.getPacketId(), destination, message),
                  session, (MQTT5Protocol) protocol, response, endPoint);
              return null;
            } else {
              if (response instanceof PubAck5 && session.hasInboundTransaction(publish.getPacketId())) {
                logger.log(ServerLogMessages.MQTT_DUPLICATE_EVENT_RECEIVED, publish.getPacketId());
                response.setStatusCode(StatusCode.PACKET_IDENTIFIER_INUSE);
                return completeImmediateResponse((MQTT5Protocol) protocol, session, response);
              }
              Message accepted = message;
              ((MQTT5Protocol) protocol).submitInboundPublish(session, () -> destination.storeMessageAsync(accepted),
                  response instanceof PubAck5 ack ? ack : null, true);
              return null;
            }
          }
        }

        if (response != null) {
          if (sent == 0) {
            response.setStatusCode(StatusCode.NO_MATCHING_SUBSCRIBERS);
          } else if (sent < 0) {
            response.setStatusCode(StatusCode.PACKET_IDENTIFIER_INUSE);
          }
        }
      } catch (IOException e) {
        try {
          endPoint.close();
        } catch (IOException ioException) {
          // we are in the midst of a close, more on
        }
        throw new MalformedException("[MQTT-3.3.5-2]");
      }
    } else {
      if (response != null) {
        response.setStatusCode(StatusCode.NOT_AUTHORISED); // Can not publish to $ topics
      }
    }
    return completeImmediateResponse((MQTT5Protocol) protocol, session, response);
  }

  private MQTTPacket5 completeImmediateResponse(MQTT5Protocol protocol, Session session, PublishMonitorPacket5 response) throws IOException {
    if (response instanceof PubAck5 ack) {
      protocol.submitInboundPublish(session, () -> CompletableFuture.completedFuture(0), ack, false);
      return null;
    }
    return response;
  }

  private void sendPreparedResponse(CompletableFuture<?> preparation, Session session,
      MQTT5Protocol protocol, PublishMonitorPacket5 response, EndPoint endPoint) {
    preparation.whenComplete((ignored, failure) -> {
      if (!protocol.isDeliverySessionActive(session) || !session.ownsInboundTransactions()) {
        return;
      }
      if (failure != null) {
        try {
          endPoint.close();
        } catch (IOException ignoredClose) {
          // Already handling a failed preparation.
        }
      } else if (response != null) {
        protocol.writeFrame(response);
      }
    });
  }
}
