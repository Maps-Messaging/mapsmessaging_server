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

import com.google.gson.JsonElement;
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
import io.mapsmessaging.engine.schema.SchemaManager;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.network.StreamSourceAddress;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.StreamEndPoint;
import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.io.connection.StreamEndPointConnection;
import io.mapsmessaging.network.io.impl.SelectorTask;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.http.HttpStreamClient;
import io.mapsmessaging.network.protocol.impl.websockets.endpoint.WebSocketStreamClient;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;

import javax.security.auth.Subject;
import java.io.IOException;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class StreamProtocol extends Protocol {

  private final StreamProtocolConfigDTO config;
  private final StreamAssembler assembler;
  private final String sessionId = "stream-" + UUID.randomUUID();
  private final Object lifecycleLock = new Object();
  private final byte[] initialRequest;
  private final StreamWireClient wireClient;
  private final CompletableFuture<Void> ready = new CompletableFuture<>();
  private Future<?> deadline;
  private long deadlineGeneration;
  private boolean closingDeadline;
  private volatile Session session;
  private volatile Destination destination;
  private volatile StreamSchemaMapping schemaMapping;
  private volatile boolean closed;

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
    String url = endPoint.getConfig().getUrl();
    if (StreamSourceAddress.isHttp(url)) {
      wireClient = new HttpStreamClient(StreamSourceAddress.webUri(url), config, this::publish);
    } else if (StreamSourceAddress.isWebSocket(url)) {
      wireClient = new WebSocketStreamClient(StreamSourceAddress.webUri(url), config, this::publish, this::queueFrame, this::closeQuietly);
    } else {
      wireClient = null;
    }
  }

  @Override
  public boolean isTransportReady() {
    return true;
  }

  @Override
  public boolean acceptsTransportEof() {
    return wireClient instanceof HttpStreamClient;
  }

  public CompletableFuture<Void> getReady() {
    return ready;
  }

  @Override
  public boolean isReadPaused() {
    return closed || (wireClient != null && wireClient.isClosing());
  }

  /** Called from the connection establishment state, before any read is registered. */
  public void startStream() throws IOException {
    StreamSchemaMapping mapping = resolveSchemaMapping();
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
      Destination resolved = null;
      if (mapping == null || !mapping.isDynamic()) {
        resolved = created.findDestination(config.getTopic(), DestinationType.TOPIC).get(10, TimeUnit.SECONDS);
        if (resolved == null || resolved.isClosed()) {
          throw new IOException("Unable to resolve stream destination " + config.getTopic());
        }
      }
      synchronized (lifecycleLock) {
        if (closed || endPoint.isClosed()) {
          throw new IOException("Stream connection closed during establishment");
        }
        session = created;
        destination = resolved;
        schemaMapping = mapping;
        installed = true;
        completedConnection();
        if (wireClient != null) {
          armDeadline(config.getResponseTimeout());
          queueFrame(wireClient.request(), null);
        } else if (initialRequest.length > 0) {
          queueFrame(initialRequest, null);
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
    if (wireClient == null) {
      ready.complete(null);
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
    if (closed) {
      packet.position(packet.limit());
      return true;
    }
    if (wireClient == null) {
      assembler.accept(packet.getRawBuffer(), this::publish);
    } else {
      wireClient.receive(packet);
      checkWireProgress();
    }
    if (endPoint instanceof StreamEndPoint && !endPoint.isClosed()) {
      registerStreamRead();
    }
    return true;
  }

  @Override
  public void endOfInput() throws IOException {
    try {
      if (wireClient != null && !closed) {
        wireClient.endOfInput();
        checkWireProgress();
      }
    } finally {
      close();
    }
  }

  private void checkWireProgress() throws IOException {
    if (closed) {
      return;
    }
    if (wireClient.isReady() && ready.complete(null) && config.getPollInterval() == 0) {
      cancelDeadline();
    }
    if (wireClient.isComplete()) {
      if (config.getPollInterval() > 0 && endPoint.getServer() instanceof EndPointConnection connection) {
        connection.completePoll(this, config.getPollInterval());
      }
      close();
    } else if (wireClient.isClosing() && !closingDeadline) {
      closingDeadline = true;
      armDeadline(Math.min(5000, config.getResponseTimeout()));
    }
  }

  private void queueFrame(byte[] bytes, Runnable completion) {
    if (!closed) {
      selectorTask.push(new StreamRequest(bytes, completion));
    }
  }

  private void armDeadline(long delay) {
    synchronized (lifecycleLock) {
      if (closed) {
        return;
      }
      cancelDeadline();
      long generation = deadlineGeneration;
      deadline = SimpleTaskScheduler.getInstance().schedule(() -> {
        synchronized (lifecycleLock) {
          if (closed || generation != deadlineGeneration) {
            return;
          }
        }
        endPoint.executeOnSelector(() -> {
          synchronized (lifecycleLock) {
            if (closed || generation != deadlineGeneration) {
              return;
            }
          }
          closeQuietly();
        });
      }, delay, TimeUnit.MILLISECONDS);
    }
  }

  private void cancelDeadline() {
    synchronized (lifecycleLock) {
      deadlineGeneration++;
      if (deadline != null) {
        deadline.cancel(false);
        deadline = null;
      }
    }
  }

  private void closeQuietly() {
    try {
      close();
    } catch (IOException failure) {
      endPoint.getLogger().log(ServerLogMessages.NETWORK_STREAM_CLOSE_FAILED, failure);
    }
  }

  private StreamSchemaMapping resolveSchemaMapping() throws IOException {
    String name = config.getSchemaName();
    String eventQuery = config.getEventQuery();
    if (name == null || name.isBlank()) {
      if (eventQuery != null && !eventQuery.isBlank()) {
        throw new IOException("Stream eventQuery requires schemaName");
      }
      return null;
    }
    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(SchemaManager.getInstance(), name, config.getTopic(), endPoint.getConfig().getName(), eventQuery);
    if (config.getMessageDefaults() != null && config.getMessageDefaults().getSchemaId() != null
        && !mapping.getOutputSchemaId().equals(config.getMessageDefaults().getSchemaId())) {
      throw new IOException(mapping.hasEventQuery() ? "Stream eventQuery output conflicts with messageDefaults.schemaId"
          : "Stream schemaName conflicts with messageDefaults.schemaId");
    }
    return mapping;
  }

  private CompletableFuture<Destination> resolveDynamicDestination(String topic) throws IOException {
    Session current = session;
    if (current == null) {
      throw new IOException("Stream session unavailable");
    }
    return current.findDestination(topic, DestinationType.TOPIC);
  }

  private Destination findDynamicDestination(String topic) throws IOException {
    try {
      return resolveDynamicDestination(topic).get(10, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted resolving stream destination", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IOException("Unable to resolve stream destination " + topic, failure);
    }
  }

  private void publish(byte[] payload) throws IOException {
    StreamSchemaMapping mapping = schemaMapping;
    String topic = config.getTopic();
    Iterable<JsonElement> events = null;
    if (mapping != null) {
      try {
        JsonElement json = mapping.decode(payload);
        if (mapping.hasEventQuery()) {
          events = mapping.extractEvents(json);
        } else if (mapping.isDynamic()) {
          topic = mapping.topicFor(json);
        }
      } catch (IOException | RuntimeException failure) {
        logMappingFailure(failure);
        return;
      }
    }
    if (events != null) {
      for (JsonElement event : events) {
        if (event == null || event.isJsonNull()) {
          continue;
        }
        byte[] encoded;
        String eventTopic;
        try {
          encoded = mapping.encodeEvent(event);
          eventTopic = mapping.topicFor(event);
        } catch (RuntimeException failure) {
          logMappingFailure(failure);
          continue;
        }
        publishPayload(encoded, mapping, eventTopic);
      }
      return;
    }
    publishPayload(payload, mapping, topic);
  }

  private void logMappingFailure(Throwable failure) {
    endPoint.getLogger().log(ServerLogMessages.NETWORK_STREAM_MESSAGE_DROPPED, config.getSchemaName());
    endPoint.getLogger().log(ServerLogMessages.NETWORK_STREAM_MAPPING_FAILED, failure);
  }

  private void publishPayload(byte[] payload, StreamSchemaMapping mapping, String topic) throws IOException {
    boolean dynamic = mapping != null && mapping.isDynamic();
    if (dynamic && config.getTopicIdleTimeoutMillis() > 0 && endPoint.getServer() instanceof StreamEndPointConnection streamConnection) {
      streamConnection.getStreamDestinations().publish(topic, config.getTopicIdleTimeoutMillis(),
          () -> resolveDynamicDestination(topic), target -> storePayload(target, payload, mapping));
    } else {
      storePayload(dynamic ? findDynamicDestination(topic) : destination, payload, mapping);
    }
  }

  private void storePayload(Destination target, byte[] payload, StreamSchemaMapping mapping) throws IOException {
    if (target == null || target.isClosed()) {
      throw new IOException("Stream destination unavailable");
    }
    MessageBuilder builder = new MessageBuilder()
        .setOpaqueData(payload)
        .setQoS(QualityOfService.AT_MOST_ONCE)
        .setRetain(false);
    if (mapping != null) {
      builder.setSchemaId(mapping.getOutputSchemaId());
      if (mapping.hasEventQuery()) {
        builder.setContentType("application/json").setPayloadUTF8(true);
      }
    }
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
      cancelDeadline();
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
        ready.completeExceptionally(new IOException("Stream connection closed before establishment"));
      }
    }
  }

  private void closeSession(Session value) {
    try {
      SessionManager.getInstance().close(value, false);
    } catch (IOException failure) {
      endPoint.getLogger().log(ServerLogMessages.NETWORK_STREAM_SESSION_CLOSE_FAILED, failure);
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
