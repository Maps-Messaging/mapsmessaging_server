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

import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.SessionContextBuilder;
import io.mapsmessaging.api.SessionManager;
import io.mapsmessaging.dto.rest.config.auth.AuthConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointConnectionServerConfigDTO;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.connection.ConnectionSessionId;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MalformedException;
import io.mapsmessaging.network.protocol.impl.mqtt5.AuthenticationContext;
import io.mapsmessaging.network.protocol.impl.mqtt5.MQTT5Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.ConnAck5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.MQTTPacket5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.StatusCode;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.MessageProperty;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.MessagePropertyFactory;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.ReceiveMaximum;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.ServerKeepAlive;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.properties.TopicAliasMaximum;
import io.mapsmessaging.network.protocol.transformation.ProtocolMessageTransformation;
import io.mapsmessaging.network.protocol.transformation.TransformationManager;

import javax.security.auth.login.LoginException;
import java.io.IOException;

public class ConnAckListener5 extends PacketListener5 {

  @Override
  public MQTTPacket5 handlePacket(MQTTPacket5 mqttPacket, Session session, EndPoint endPoint, Protocol protocol) throws MalformedException {
    MQTT5Protocol mqtt5Protocol = (MQTT5Protocol) protocol;
    ConnAck5 connAck = (ConnAck5) mqttPacket;
    if (connAck.getStatusCode() == StatusCode.SUCCESS) {
      MessageProperty aliasMaximum = connAck.getProperties().get(MessagePropertyFactory.TOPIC_ALIAS_MAXIMUM);
      mqtt5Protocol.setOutboundTopicAliasMaximum(aliasMaximum == null ? 0 : ((TopicAliasMaximum) aliasMaximum).getTopicAliasMaximum());
    }
    if (mqtt5Protocol.getSession() != null) {
      Session activeSession = mqtt5Protocol.getSession();
      mqtt5Protocol.recoverOutgoingDeliveries().thenRun(() -> {
        if (mqtt5Protocol.isDeliverySessionActive(activeSession)) {
          activeSession.resumeState();
          protocol.setConnected(true);
        }
      });
      return null; // already connected
    }

    EndPointConnectionServerConfigDTO connectionConfig = (EndPointConnectionServerConfigDTO) endPoint.getConfig();
    AuthConfigDTO config = connectionConfig.getAuthConfig();

    String sess = mqtt5Protocol.getConnectionSessionId();
    if (sess == null && config.getSessionId() != null) {
      sess = ConnectionSessionId.derive(config.getSessionId(), ConnectionSessionId.namespaces(connectionConfig.getLinkConfigs()));
    }
    String user = config.getUsername();
    String pass = config.getPassword();

    if (connAck.getStatusCode() != StatusCode.SUCCESS) {
      logger.log(ServerLogMessages.MQTT5_CONNECTION_FAILED, connAck.getStatusCode());
      closeEndPoint(endPoint);
      return null;
    }

    if (sess == null) {
      closeEndPoint(endPoint);
      throw new MalformedException("MQTT 5 connection session identifier is required");
    }

    SessionContextBuilder scb = new SessionContextBuilder(sess, new ProtocolClientConnection(protocol));
    MessageProperty receiveMaximum = connAck.getProperties().get(MessagePropertyFactory.RECEIVE_MAXIMUM);
    scb.setReceiveMaximum(receiveMaximum == null ? mqtt5Protocol.getClientReceiveMaximum() : ((ReceiveMaximum) receiveMaximum).getReceiveMaximum());
    handleSessionCreation(protocol, sess, connAck, scb, endPoint, user, pass);
    return null;
  }

  private void handleSessionCreation(Protocol protocol, String sessionId, ConnAck5 connAck, SessionContextBuilder scb, EndPoint endPoint, String user, String pass) throws MalformedException {
    try {
      Session session = createSession((MQTT5Protocol) protocol, connAck, scb, user, pass);
      protocol.setSession(session);
      ProtocolMessageTransformation transformation = TransformationManager.getInstance().getTransformation(endPoint.getProtocol(), endPoint.getName(), "mqtt", session.getSecurityContext().getUsername());
      protocol.setProtocolMessageTransformation(transformation);
      session.login();
      ((MQTT5Protocol) protocol).recoverOutgoingDeliveries().thenRun(() -> {
        if (((MQTT5Protocol) protocol).isDeliverySessionActive(session)) {
          session.resumeState();
          protocol.setConnected(true);
        }
      });
    } catch (LoginException | IOException | java.io.UncheckedIOException e) {
      logger.log(ServerLogMessages.MQTT5_FAILED_CONSTRUCTION, e, sessionId);
      closeEndPoint(endPoint);
      throw new MalformedException("Unable to construct the MQTT 5 client session", e);
    }
  }

  private Session createSession(MQTT5Protocol protocol, ConnAck5 connect, SessionContextBuilder scb, String user, String pass) throws LoginException, IOException {
    MessageProperty keepAliveProp = connect.getProperties().get(MessagePropertyFactory.SERVER_KEEPALIVE);
    int keepAlive = (int) (protocol.getKeepAlive() / 1000L);
    if (keepAliveProp != null) {
      keepAlive = ((ServerKeepAlive) keepAliveProp).getServerKeepAlive();
    }
    protocol.setKeepAlive(keepAlive * 1000L);
    scb.setPersistentSession(true);
    // Session Present describes state held by the remote broker. It must not delete the
    // local engine subscription and its queued messages when the peer loses that state.
    scb.setResetState(false);
    scb.setSessionExpiry(protocol.getMqttConfig().getMaximumSessionExpiry());

    if (pass != null && !pass.isEmpty()) {
      scb.setPassword(pass.toCharArray());
    }
    if (user != null && !user.isEmpty()) {
      scb.setUsername(user);
    }

    String duplicateReport = connect.getProperties().getDuplicateReport();
    if (!duplicateReport.isEmpty()) {
      logger.log(ServerLogMessages.MQTT5_DUPLICATE_PROPERTIES_DETECTED, duplicateReport);
    }
    AuthenticationContext context = protocol.getAuthenticationContext();
    scb.isAuthorized(context != null && context.isComplete() && context.getUsername() != null);
    return SessionManager.getInstance().create(scb.build(), protocol);
  }

  private void closeEndPoint(EndPoint endPoint) {
    try {
      endPoint.close();
    } catch (IOException ignored) {
      // The connection is already unusable.
    }
  }
}
