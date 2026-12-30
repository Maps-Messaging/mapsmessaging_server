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

package io.mapsmessaging.network.protocol.impl.stream;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.MessageBuilder;
import io.mapsmessaging.api.MessageEvent;
import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.SessionContextBuilder;
import io.mapsmessaging.api.SessionManager;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.dto.rest.protocol.ProtocolInformationDTO;
import io.mapsmessaging.engine.destination.MessageOverrides;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.StreamEndPoint;
import io.mapsmessaging.network.io.impl.SelectorTask;
import io.mapsmessaging.network.protocol.Protocol;

import javax.security.auth.Subject;
import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class StreamProtocol extends Protocol {

  private final StreamProtocolConfigDTO config;
  private final StreamAssembler assembler;
  private final String sessionId = "stream-" + UUID.randomUUID();
  private final Object lifecycleLock = new Object();
  private final byte[] initialRequest;
  private volatile Session session;
  private volatile Destination destination;
  private boolean closed;

  public StreamProtocol(EndPoint endPoint, StreamProtocolConfigDTO config) throws IOException {
    super(endPoint, config);
    this.config = config;
    assembler = new StreamAssembler(config.getAssemblyType(), config.getMaxBufferSize(), config.getLengthFieldSize(), config.getEndianness(), endPoint.isUDP());
    initialRequest = config.getInitialRequest().getBytes(StandardCharsets.UTF_8);
    EndPointConfigDTO configured = endPoint.getConfig().getEndPointConfig();
    EndPointConfigDTO buffers = new EndPointConfigDTO(configured.getType());
    long minimumRead = endPoint.isUDP() ? 65535 : endPoint.isSSL() ? 32768 : 1;
    buffers.setServerReadBufferSize(Math.max(minimumRead, configured.getServerReadBufferSize()));
    buffers.setServerWriteBufferSize(configured.getServerWriteBufferSize());
    selectorTask = new SelectorTask(this, buffers, endPoint.isUDP());
  }

  @Override
  public boolean isTransportReady() {
    return true;
  }

  /** Called from the connection establishment state, before any read is registered. */
  public void startStream() throws IOException {
    SessionContextBuilder builder = new SessionContextBuilder(sessionId, new ProtocolClientConnection(this));
    builder.setUsername("anonymous").setPassword(new char[0]).setSessionExpiry(0).setPersistentSession(false).setReceiveMaximum(1);
    CompletableFuture<Session> pending = SessionManager.getInstance().createAsync(builder.build(), this);
    Session created;
    try {
      created = pending.get(10, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      pending.thenAccept(this::closeSession);
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted creating stream session", failure);
    } catch (ExecutionException | TimeoutException failure) {
      pending.thenAccept(this::closeSession);
      throw new IOException("Unable to create stream session", failure);
    }

    boolean installed = false;
    try {
      created.login();
      created.start();
      Destination resolved = created.findDestination(config.getTopic(), DestinationType.TOPIC).get(10, TimeUnit.SECONDS);
      if (resolved == null || resolved.isClosed()) {
        throw new IOException("Unable to resolve stream destination " + config.getTopic());
      }
      synchronized (lifecycleLock) {
        if (closed || endPoint.isClosed()) {
          throw new IOException("Stream connection closed during establishment");
        }
        session = created;
        destination = resolved;
        installed = true;
        completedConnection();
        if (initialRequest.length > 0) {
          selectorTask.push(new StreamRequest(initialRequest));
        }
        registerStreamRead();
      }
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted establishing stream destination", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IOException("Unable to resolve stream destination", failure);
    } finally {
      if (!installed) {
        closeSession(created);
      }
    }
  }

  private void registerStreamRead() throws IOException {
    if (endPoint instanceof StreamEndPoint) {
      endPoint.register(SelectionKey.OP_READ, selectorTask.getReadTask());
    } else {
      registerRead();
    }
  }

  @Override
  public boolean processPacket(Packet packet) throws IOException {
    assembler.accept(packet.getRawBuffer(), this::publish);
    if (endPoint instanceof StreamEndPoint && !endPoint.isClosed()) {
      registerStreamRead();
    }
    return true;
  }

  private void publish(byte[] payload) throws IOException {
    Destination target = destination;
    if (target == null || target.isClosed()) {
      throw new IOException("Stream destination unavailable");
    }
    MessageBuilder builder = new MessageBuilder()
        .setOpaqueData(payload)
        .setQoS(QualityOfService.AT_MOST_ONCE)
        .setRetain(false);
    target.storeMessage(MessageOverrides.createMessageBuilder(config.getMessageDefaults(), builder).build());
    receivedMessage();
  }

  @Override
  public void close() throws IOException {
    Session previous;
    synchronized (lifecycleLock) {
      if (closed) {
        return;
      }
      closed = true;
      previous = session;
      session = null;
      destination = null;
      selectorTask.close();
    }
    try {
      if (previous != null) {
        SessionManager.getInstance().close(previous, false);
      }
    } finally {
      try {
        super.close();
      } finally {
        setConnected(false);
      }
    }
  }

  private void closeSession(Session value) {
    try {
      SessionManager.getInstance().close(value, false);
    } catch (IOException failure) {
      endPoint.getLogger().log(ServerLogMessages.SESSION_CLOSE_EXCEPTION, failure);
    }
  }

  @Override
  public Subject getSubject() {
    Session current = session;
    return current == null ? null : current.getSecurityContext().getSubject();
  }

  @Override
  public void sendMessage(MessageEvent messageEvent) {
    // Streams are ingress-only.
  }

  @Override
  public ProtocolInformationDTO getInformation() {
    ProtocolInformationDTO information = new ProtocolInformationDTO();
    updateInformation(information);
    return information;
  }

  @Override
  public String getName() {
    return "stream";
  }

  @Override
  public String getSessionId() {
    return sessionId;
  }

  @Override
  public String getVersion() {
    return "1";
  }
}
