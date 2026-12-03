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

import io.mapsmessaging.BuildInfo;
import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.SessionContextBuilder;
import io.mapsmessaging.api.SessionManager;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.MqttKeepAliveManager;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MalformedException;
import io.mapsmessaging.network.protocol.impl.mqtt5.AuthenticationContext;
import io.mapsmessaging.network.protocol.impl.mqtt5.DefaultConstants;
import io.mapsmessaging.network.protocol.impl.mqtt5.MQTT5Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.ConnAck5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.Connect5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.MQTTPacket5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.StatusCode;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.*;
import io.mapsmessaging.network.protocol.transformation.ProtocolMessageTransformation;
import io.mapsmessaging.network.protocol.transformation.TransformationManager;
import io.mapsmessaging.security.uuid.UuidGenerator;

import javax.security.auth.login.LoginException;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;

public class ConnectListener5 extends PacketListener5 {

  @Override
  public MQTTPacket5 handlePacket(MQTTPacket5 mqttPacket, Session shouldBeNull, EndPoint endPoint, Protocol protocol) throws MalformedException {
    rejectSecondConnect(shouldBeNull, protocol);
    Connect5 connect = (Connect5) mqttPacket;
    ConnAck5 connAck = new ConnAck5();
    AuthenticationMethod requestedMethod = (AuthenticationMethod) connect.getProperties().get(MessagePropertyFactory.AUTHENTICATION_METHOD);
    AuthenticationContext configuredAuthentication = ((MQTT5Protocol) protocol).getAuthenticationContext();
    if (requestedMethod != null && (configuredAuthentication == null || !configuredAuthentication.getAuthMethod().equals(requestedMethod.getAuthenticationMethod()))) {
      // MQTT-4.12.0-1: an unsupported enhanced authentication method cannot
      // fall through into ordinary username/password session establishment.
      connAck.setStatusCode(StatusCode.BAD_AUTHENTICATION_METHOD);
      closeAfterAcknowledgement((MQTT5Protocol) protocol, connAck, endPoint);
      return connAck;
    }

    String sessionId = connect.getSessionId();
    if (sessionId.isEmpty()) {
      sessionId = UuidGenerator.getInstance().generate().toString();
      connAck.add(new AssignedClientIdentifier(sessionId));
    }
    if (sessionId.contains("?Transformation=")) {
      String transformation = sessionId.split("\\?Transformation=")[1];
      sessionId = sessionId.split("\\?Transformation=")[0];
      protocol.setProtocolMessageTransformation(TransformationManager.getInstance().getTransformation(transformation));
    }
    SessionContextBuilder scb = new SessionContextBuilder(sessionId, new ProtocolClientConnection(protocol));
    scb.setReceiveMaximum(((MQTT5Protocol) protocol).getClientReceiveMaximum());
    boolean sendResponseInfo = parseProperties((MQTT5Protocol) protocol, connect, scb);

    if (!connect.isCleanSession() && sessionId.isEmpty()) {
      connAck.setStatusCode(StatusCode.CLIENT_IDENTIFIER_NOT_VALID);
    } else {
      handleSessionCreation(protocol, sessionId, connect, connAck, scb, endPoint, sendResponseInfo);
      return null;
    }

    if (connAck.getStatusCode() != StatusCode.SUCCESS) {
      closeAfterAcknowledgement((MQTT5Protocol) protocol, connAck, endPoint);
      logger.log(ServerLogMessages.MQTT5_CONNECTION_FAILED, connAck.toString());
    }
    if (sendResponseInfo) {
      connAck.add(new ResponseInformation(connAck.getStatusCode().getDescription()));
    }
    return connAck;
  }

  private void rejectSecondConnect(Session session, Protocol protocol) throws MalformedException {
    if (session != null) {
      logger.log(ServerLogMessages.MQTT5_SECOND_CONNECT);
      try {
        protocol.close();
      } catch (IOException e) {
        // Ignore this size we know its an issue and the end point may already be closed
      }
      throw new MalformedException("[MQTT-3.1.0-2]");
    }
  }

  private void closeAfterAcknowledgement(MQTT5Protocol protocol, ConnAck5 connAck, EndPoint endPoint) {
    protocol.setClosing(true);
    connAck.setCallback(() -> {
      try {
        endPoint.close();
      } catch (IOException e) {
        logger.log(ServerLogMessages.END_POINT_CLOSE_EXCEPTION, e);
      }
    });
  }

  private void handleSessionCreation(Protocol protocol, String sessionId, Connect5 connect, ConnAck5 connAck, SessionContextBuilder scb, EndPoint endPoint) throws MalformedException {
    handleSessionCreation(protocol, sessionId, connect, connAck, scb, endPoint, false);
  }

  private void handleSessionCreation(Protocol protocol, String sessionId, Connect5 connect, ConnAck5 connAck, SessionContextBuilder scb, EndPoint endPoint, boolean sendResponseInfo) throws MalformedException {
    MQTT5Protocol mqtt = (MQTT5Protocol) protocol;
    try {
      mqtt.suspendReadUntilEstablished();
      createSession(mqtt, sessionId, connect, scb).whenComplete((session, failure) -> {
        if (endPoint.isClosed()) {
          if (session != null)
            SessionManager.getInstance().closeAsync(session, false);
          return;
        }
        if (failure != null || session == null) {
          Throwable reason = failure == null ? new IOException("No session created") : failure;
          while (reason instanceof java.util.concurrent.CompletionException && reason.getCause() != null) {
            reason = reason.getCause();
          }
          logger.log(ServerLogMessages.MQTT5_FAILED_CONSTRUCTION, reason, sessionId);
          if (reason instanceof LoginException) {
            try {
              endPoint.close();
            } catch (IOException ignored) {
              // Session construction was rejected; the endpoint is unusable.
            }
            return;
          }
          connAck.setStatusCode(StatusCode.TOPIC_NAME_INVALID);
        } else {
          try {
            mqtt.setSession(session);
            ProtocolMessageTransformation transformation = TransformationManager.getInstance().getTransformation(endPoint.getProtocol(), endPoint.getName(), "mqtt", session.getSecurityContext().getUsername());
            protocol.setProtocolMessageTransformation(transformation);
            login(session, connAck, mqtt);
          } catch (IOException failureDuringLogin) {
            logger.log(ServerLogMessages.MQTT5_FAILED_CONSTRUCTION, failureDuringLogin, sessionId);
            connAck.setStatusCode(StatusCode.BAD_USERNAME_PASSWORD);
          } catch (RuntimeException failureDuringSetup) {
            logger.log(ServerLogMessages.MQTT5_FAILED_CONSTRUCTION, failureDuringSetup, sessionId);
            connAck.setStatusCode(StatusCode.TOPIC_NAME_INVALID);
          }
        }
        if (connAck.getStatusCode() != StatusCode.SUCCESS) {
          closeAfterAcknowledgement(mqtt, connAck, endPoint);
          logger.log(ServerLogMessages.MQTT5_CONNECTION_FAILED, connAck.toString());
        }
        if (sendResponseInfo) {
          connAck.add(new ResponseInformation(connAck.getStatusCode().getDescription()));
        }
        fitServerReference(connect, connAck);
        mqtt.sendConnectAck(connAck);
        if (connAck.getStatusCode() == StatusCode.SUCCESS)
          mqtt.establishmentComplete();
      });
    } catch (IOException | RuntimeException failure) {
      logger.log(ServerLogMessages.MQTT5_FAILED_CONSTRUCTION, failure, sessionId);
      connAck.setStatusCode(StatusCode.TOPIC_NAME_INVALID);
      closeAfterAcknowledgement(mqtt, connAck, endPoint);
      if (sendResponseInfo)
        connAck.add(new ResponseInformation(connAck.getStatusCode().getDescription()));
      fitServerReference(connect, connAck);
      mqtt.sendConnectAck(connAck);
    }
  }

  private void fitServerReference(Connect5 connect, ConnAck5 connAck) {
    MaximumPacketSize maximum = (MaximumPacketSize) connect.getProperties().get(MessagePropertyFactory.MAXIMUM_PACKET_SIZE);
    if (maximum == null || connAck.getProperties().get(MessagePropertyFactory.SERVER_REFERENCE) == null) {
      return;
    }
    int propertiesSize = connAck.propertiesSize();
    int remainingLength = 2 + connAck.lengthSize(propertiesSize) + propertiesSize;
    long packetSize = 1L + connAck.lengthSize(remainingLength) + remainingLength;
    if (packetSize > maximum.getMaximumPacketSize()) {
      connAck.getProperties().remove(MessagePropertyFactory.SERVER_REFERENCE);
    }
  }

  private void login(Session session, ConnAck5 connAck, MQTT5Protocol protocol) throws IOException {
    session.login();
    connAck.setStatusCode(StatusCode.SUCCESS);
    connAck.setRestoredFlag(session.isRestored());
    connAck.add(new ServerReference("Build Date:" + BuildInfo.getBuildDate() + " BuildVersion:" + BuildInfo.getBuildVersion())).add(new RetainAvailable(true)).add(new SubscriptionIdentifiersAvailable(true)).add(new WildcardSubscriptionsAvailable(true)).add(new SharedSubscriptionsAvailable(true)).add(new ServerKeepAlive(((int) protocol.getTimeOut() / 1000))).add(new ReceiveMaximum(protocol.getServerReceiveMaximum())).add(new TopicAliasMaximum(protocol.getClientTopicAliasMapping().getMaximum()));
    if (protocol.getAuthenticationContext() != null && protocol.getAuthenticationContext().getAuthenticationMethod() != null) {
      String auth = protocol.getAuthenticationContext().getAuthenticationMethod().getAuthenticationMethod();
      connAck.add(new AuthenticationMethod(auth));
      byte[] finalData = protocol.getAuthenticationContext().getFinalAuthenticationData();
      if (finalData != null && finalData.length > 0) {
        connAck.add(new AuthenticationData(finalData));
      }
    }
    connAck.setCallback(() -> {
      protocol.recoverOutgoingDeliveries().thenRun(() -> {
        if (protocol.isDeliverySessionActive(session))
          session.resumeState();
      });
    });
  }

  private CompletableFuture<Session> createSession(MQTT5Protocol protocol, String sessionId, Connect5 connect, SessionContextBuilder scb) throws IOException {
    int keepAlive = MqttKeepAliveManager.negotiateServerKeepAlive(connect.getKeepAlive(), protocol.getMinimumKeepAlive(), protocol.getMqttConfig().getMaxServerKeepAlive());
    protocol.setKeepAlive(keepAlive * 1000L);

    scb.setResetState(connect.isCleanSession());

    if (connect.hasPassword()) {
      scb.setPassword(connect.getPassword());
    }
    if (connect.hasUsername()) {
      scb.setUsername(connect.getUsername());
    }

    if (connect.isWillFlag()) {
      Message message = PublishListener5.createMessage(sessionId, connect.getWillProperties().values(), DefaultConstants.PRIORITY, connect.isWillRetain(), connect.getWillMsg(), connect.getWillQOS(), protocol.getProtocolMessageTransformation(), protocol);
      scb.setWillMessage(message).setWillTopic(connect.getWillTopic());
    }

    for (MessageProperty property : connect.getWillProperties().values()) {
      if (property.getId() == MessagePropertyFactory.WILL_DELAY_INTERVAL) {
        scb.setWillDelayInterval(((WillDelayInterval) property).getWillDelayInterval());
      }
    }
    String duplicateReport = connect.getProperties().getDuplicateReport();
    if (!duplicateReport.isEmpty()) {
      logger.log(ServerLogMessages.MQTT5_DUPLICATE_PROPERTIES_DETECTED, duplicateReport);
    }
    AuthenticationContext context = protocol.getAuthenticationContext();
    if (context != null && context.isComplete() && context.getUsername() != null) {
      scb.setUsername(context.getUsername());
      scb.isAuthorized(true);
    } else {
      scb.isAuthorized(false);
    }
    return SessionManager.getInstance().createAsync(scb.build(), protocol);
  }

  private boolean parseProperties(MQTT5Protocol protocol, Connect5 connect, SessionContextBuilder scb) {
    boolean sendResponseInfo = false;
    int topicAliasMaximum = 0;
    scb.setSessionExpiry(DefaultConstants.SESSION_TIME_OUT);
    scb.setReceiveMaximum(DefaultConstants.CLIENT_RECEIVE_MAXIMUM);
    scb.setPersistentSession(DefaultConstants.SESSION_TIME_OUT != 0);
    for (MessageProperty property : connect.getProperties().values()) {
      switch (property.getId()) {
        case MessagePropertyFactory.SESSION_EXPIRY_INTERVAL:
          scb.setSessionExpiry(((SessionExpiryInterval) property).getExpiry());
          scb.setPersistentSession(scb.getSessionExpiry() != 0);
          break;

        case MessagePropertyFactory.RECEIVE_MAXIMUM:
          scb.setReceiveMaximum(((ReceiveMaximum) property).getReceiveMaximum());
          break;

        case MessagePropertyFactory.MAXIMUM_PACKET_SIZE:
          protocol.setMaxBufferSize(((MaximumPacketSize) property).getMaximumPacketSize());
          break;

        case MessagePropertyFactory.TOPIC_ALIAS_MAXIMUM:
          topicAliasMaximum = ((TopicAliasMaximum) property).getTopicAliasMaximum();
          break;

        case MessagePropertyFactory.REQUEST_RESPONSE_INFORMATION:
          sendResponseInfo = true;
          break;

        case MessagePropertyFactory.REQUEST_PROBLEM_INFORMATION:
          protocol.setSendProblemInformation(true);
          break;

        case MessagePropertyFactory.USER_PROPERTY:
          scb.setUserProperty((UserProperty) property);
          break;

        default:
          logger.log(ServerLogMessages.MQTT5_UNHANDLED_PROPERTY, property.toString());
      }
    }
    protocol.setOutboundTopicAliasMaximum(topicAliasMaximum);
    return sendResponseInfo;
  }
}
