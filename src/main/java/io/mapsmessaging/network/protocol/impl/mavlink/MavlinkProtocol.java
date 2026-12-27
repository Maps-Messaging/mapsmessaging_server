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

package io.mapsmessaging.network.protocol.impl.mavlink;

import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.mapsmessaging.api.*;
import io.mapsmessaging.api.features.ClientAcknowledgement;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.api.message.TypedData;
import io.mapsmessaging.dto.rest.config.protocol.ProtocolConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.MavlinkAcceptedSourceDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.MavlinkConfigDTO;
import io.mapsmessaging.dto.rest.protocol.ProtocolInformationDTO;
import io.mapsmessaging.dto.rest.protocol.impl.MavlinkProtocolInformation;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.mavlink.MavlinkEventFactory;
import io.mapsmessaging.mavlink.ProcessedFrame;
import io.mapsmessaging.mavlink.message.Frame;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mavlink.monitor.SequenceResult;
import io.mapsmessaging.network.protocol.impl.mavlink.monitor.SequenceTracker;
import io.mapsmessaging.schemas.config.impl.MavlinkSchemaConfig;
import io.mapsmessaging.schemas.formatters.MessageFormatter;
import io.mapsmessaging.schemas.formatters.MessageFormatterFactory;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;

import javax.security.auth.Subject;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static io.mapsmessaging.logging.ServerLogMessages.*;

public class MavlinkProtocol extends Protocol {

  private static final String COMPONENT_ID_KEY = "componentId";
  private static final String HEADER_KEY = "header";
  private static final String MAVLINK_NAME = "mavlink";
  private static final String SEQUENCE_KEY = "sequence";
  private static final String SYSTEM_ID_KEY = "systemId";


  private static final int MAV_AUTOPILOT_ARDUPILOTMEGA = 3;
  private static final int MAV_AUTOPILOT_PX4 = 12;

  private static final Logger logger = LoggerFactory.getLogger(MavlinkProtocol.class);

  private final Gson gson;
  private final MavlinkConnectionManager factory;
  private final MavlinkDeviceKey key;
  protected final MavlinkConfigDTO mavlinkConfig;
  protected Session session;
  private final Map<Integer, MavlinkAcceptedSourceDTO> acceptedComponents;
  private final Map<Integer, SequenceTracker> sequenceTrackers;
  private final String outboundTopicName;
  private final String cancellationTopicName;
  // Parsing and dialect replacement stay on the selector thread or the serial port
  // single-thread read executor; the factory maintains mutable per-stream context.
  protected MavlinkEventFactory mavlinkEventFactory;
  protected final MessageFormatter formatter;
  private final QualityOfService qos;
  private final boolean storeOffline;
  private final AtomicInteger sequenceCounter = new AtomicInteger(0);
  private final MavlinkHeartbeatEmitter heartbeatEmitter;
  private final MavlinkTransactionManager transactionManager;
  private final MavlinkTransactionStatusDispatcher statusDispatcher;
  private ScheduledFuture<?> heartbeatFuture;
  private boolean detectedDialect = false;


  protected MavlinkProtocol(@NonNull @NotNull MavlinkConnectionManager factory, @NonNull @NotNull MavlinkDeviceKey key, @NonNull @NotNull EndPoint endPoint, @NotNull @NonNull ProtocolConfigDTO protocolConfig) throws IOException {
    super(endPoint, protocolConfig);
    this.factory = factory;
    this.key = key;
    sequenceTrackers = new ConcurrentHashMap<>();
    this.mavlinkConfig = (MavlinkConfigDTO) protocolConfig;
    mavlinkConfig.validateLocalMavlinkIdentity();
    String dialectName = mavlinkConfig.getDialectName();
    mavlinkEventFactory = MavlinkInterfaceManager.loadDialect(dialectName);

    MavlinkSchemaConfig config = new MavlinkSchemaConfig();
    config.setDialect(dialectName);
    formatter = MessageFormatterFactory.getInstance().getFormatter(config);

    if (mavlinkConfig.getAcceptedSources() != null) {
      acceptedComponents = new LinkedHashMap<>();
      for (MavlinkAcceptedSourceDTO acceptedSourceDTO : mavlinkConfig.getAcceptedSources()) {
        if (acceptedSourceDTO.getSystemId() == key.getSystemId()) {
          acceptedComponents.put(acceptedSourceDTO.getComponentId(), acceptedSourceDTO);
        }
      }
    } else {
      acceptedComponents = null;
    }

    storeOffline = mavlinkConfig.isStoreOffline();
    qos = QualityOfService.getInstance(mavlinkConfig.getQualityOfService());
    gson = GsonFactory.createStrictJsonWithSafeFloats();

    try {
      session = buildSession(key.getRemoteAddress().getHostName() + "_" + key.getRemotePort() + "_" + key.getSystemId(), mavlinkConfig.getMaximumSessionExpiry());
    } catch (ExecutionException | TimeoutException e) {
      throw new IOException(e);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while creating MAVLink session", e);
    }

    String outboundTopic = mavlinkConfig.getOutboundTopicName();
    if (outboundTopic != null && !outboundTopic.isEmpty()) {
      outboundTopic = outboundTopic.replace("{interfaceName}", endPoint.getConfig().getName());
      SubscriptionContextBuilder subscriptionContextBuilder = new SubscriptionContextBuilder(outboundTopic, ClientAcknowledgement.AUTO);
      subscriptionContextBuilder.setQos(qos);
      subscriptionContextBuilder.setReceiveMaximum(10);
      subscriptionContextBuilder.setNoLocalMessages(true);
      session.addSubscription(subscriptionContextBuilder.build());
      SubscriptionContextBuilder cancellationSubscription = new SubscriptionContextBuilder(outboundTopic + "/cancel", ClientAcknowledgement.AUTO);
      cancellationSubscription.setQos(qos);
      cancellationSubscription.setReceiveMaximum(10);
      cancellationSubscription.setNoLocalMessages(true);
      session.addSubscription(cancellationSubscription.build());
    }
    outboundTopicName = outboundTopic;
    cancellationTopicName = outboundTopic == null || outboundTopic.isEmpty() ? null : outboundTopic + "/cancel";
    statusDispatcher = new MavlinkTransactionStatusDispatcher();
    transactionManager = new MavlinkTransactionManager(this::sendTransactionFrame, this::publishTransactionStatus,
        outboundTopicName == null ? null : outboundTopicName + "/transactions", key.getSystemId(), mavlinkConfig, endPoint.isUDP());
    if (mavlinkConfig.hasLocalMavlinkIdentity()) {
      SocketAddress heartbeatAddress = endPoint.isUDP() ? parseSocketAddress(endPoint.getRemoteSocketAddress()) : null;
      heartbeatEmitter = new MavlinkHeartbeatEmitter(sequenceCounter, endPoint, mavlinkConfig, heartbeatAddress);
    } else {
      heartbeatEmitter = null;
    }
    startHeartbeatIfConfigured();
  }

  @Override
  public void close() throws IOException {
    if (transactionManager != null) {
      transactionManager.close();
    }
    statusDispatcher.close();
    stopHeartbeat();
    try {
      if (!session.isClosed()) {
        SessionManager.getInstance().close(session, false);
      }
      endPoint.close();
      if (mbean != null) {
        mbean.close();
      }
      super.close();
    } finally {
      factory.close(key);
    }
  }

  @Override
  public Subject getSubject() {
    return session.getSecurityContext().getSubject();
  }

  @Override
  public ProtocolInformationDTO getInformation() {
    MavlinkProtocolInformation information = new MavlinkProtocolInformation();
    updateInformation(information);
    Session currentSession = session;
    if (currentSession != null) {
      information.setSessionInfo(currentSession.getSessionInformation());
    }
    return information;
  }

  @Override
  public void sendMessage(@NotNull @NonNull MessageEvent messageEvent) {
    try {
      byte[] correlationData = messageEvent.getMessage().getCorrelationData();
      if (correlationData == null || correlationData.length == 0) {
        logger.log(MAVLINK_OUTBOUND_MESSAGE_IGNORED_NO_CORRELATION, endPoint.getName());
        return;
      }

      String correlationId = new String(correlationData, StandardCharsets.UTF_8);
      if (!correlationId.startsWith("ID#")) {
        logger.log(MAVLINK_OUTBOUND_MESSAGE_IGNORED_INVALID_CORRELATION, endPoint.getName(), correlationId);
        return;
      }

      String[] parts = correlationId.split("#", 3);
      if (parts.length != 3) {
        logger.log(MAVLINK_OUTBOUND_MESSAGE_IGNORED_INVALID_CORRELATION, endPoint.getName(), correlationId);
        return;
      }

      String endpointId = Long.toString(endPoint.getId());
      if (!endpointId.equals(parts[1])) {
        logger.log(MAVLINK_OUTBOUND_MESSAGE_IGNORED_ENDPOINT_MISMATCH, endPoint.getName(), parts[1], endpointId);
        return;
      }

      String json = new String(messageEvent.getMessage().getOpaqueData(), StandardCharsets.UTF_8);
      JsonElement outbound = JsonParser.parseString(json);
      if (cancellationTopicName != null && cancellationTopicName.equals(messageEvent.getDestinationName())) {
        if (!outbound.isJsonObject()) {
          logger.log(MAVLINK_FAILED_SENDING_OUTBOUND_PACKET, endPoint.getName(), "invalid-cancellation-request",
              new IllegalArgumentException("Cancellation requires a JSON object with a transactionId"));
          return;
        }
        transactionManager.cancelRequest(outbound.getAsJsonObject(), parts[2]);
        return;
      }
      if (outbound.isJsonArray()) {
        transactionManager.submitNative(outbound, parts[2]);
      } else {
        JsonObject request = outbound.getAsJsonObject();
        if (request.has("operation") || request.has("messages") || isMavlinkCommand(request)) {
          transactionManager.submitNative(request, parts[2]);
        } else if (mavlinkConfig.hasLocalMavlinkIdentity()) {
          sendData(request, parts[2]);
        }
      }
    } catch (RuntimeException e) {
      logger.log(MAVLINK_FAILED_SENDING_OUTBOUND_PACKET, endPoint.getName(), "message-event", e);
    } finally {
      messageEvent.getCompletionTask().run();
    }
  }

  private static boolean isMavlinkCommand(JsonObject request) {
    if (!request.has("header") || !request.get("header").isJsonObject()) {
      return false;
    }
    JsonObject header = request.getAsJsonObject("header");
    if (!header.has("messageId") || header.get("messageId").isJsonNull()) {
      return false;
    }
    int messageId = header.get("messageId").getAsInt();
    return messageId == 75 || messageId == 76;
  }

  private void sendData(JsonObject input, String socketAddressText) {
    try {
      sendTransactionFrame(input, socketAddressText);
    } catch (Exception e) {
      logger.log(MAVLINK_FAILED_SENDING_OUTBOUND_PACKET, endPoint.getName(), socketAddressText, e);
    }
  }

  private void sendTransactionFrame(JsonObject input, String socketAddressText) throws Exception {
    int system;
    int component;
    synchronized (mavlinkConfig) {
      if (!mavlinkConfig.hasLocalMavlinkIdentity()) {
        throw new IllegalStateException("MAVLink endpoint is listen-only");
      }
      system = mavlinkConfig.getSystemId();
      component = mavlinkConfig.getComponentId();
    }
    overrideSequence(input, system, component);
    validateOutboundHeader(input);
    byte[] frame = formatter.parseFromJson(input);
    Packet packet = new Packet(ByteBuffer.wrap(frame));
    if (endPoint.isUDP()) {
      packet.setFromAddress(parseSocketAddress(socketAddressText));
    }
    if (!mavlinkConfig.matchesLocalMavlinkIdentity(system, component)) {
      throw new IllegalStateException("MAVLink local identity changed during encoding");
    }
    endPoint.sendPacket(packet);
    factory.writeTlog(frame);
  }

  private void publishTransactionStatus(String topic, JsonObject status) {
    Message message = new MessageBuilder()
        .setContentType("application/json")
        .setOpaqueData(status.toString().getBytes(StandardCharsets.UTF_8))
        .setQoS(qos)
        .setRetain(false)
        .storeOffline(storeOffline)
        .build();
    statusDispatcher.dispatch(() -> sendMessage(topic, message));
  }

  public static String toHexDump(byte[] data) {
    StringBuilder output = new StringBuilder(data.length * 3);
    for (byte value : data) {
      output.append(String.format("%02X ", value & 0xFF));
    }
    return output.toString().trim();
  }

  @Override
  public boolean processPacket(@NonNull @NotNull Packet packet) throws IOException {
    return true;
  }

  public void processRawFrame(byte[] raw, String socketAddress) throws IOException {
    endPoint.getEndPointStatus().incrementReceivedMessages();
    endPoint.updateReadBytes(raw.length);
    ProcessedFrame env = mavlinkEventFactory.unpack(endPoint.getName(), ByteBuffer.wrap(raw)).orElse(null);
    if (env == null || !env.isValid()) {
      return;
    }
    if (env.getFrame().getSystemId() == 0 || env.getFrame().getComponentId() == 0) {
      return;
    }
    if (!detectedDialect && env.getFrame().getMessageId() == 0) {
      detectedDialect = true;
      if (env.getFields().containsKey("autopilot")) {
        int val = (int) env.getFields().get("autopilot");
        String selectedDialect = switch (val) {
          case MAV_AUTOPILOT_ARDUPILOTMEGA -> "ardupilot/all";
          case MAV_AUTOPILOT_PX4 -> "common";
          default -> null;
        };
        if (selectedDialect != null) {
          try {
            mavlinkEventFactory = MavlinkInterfaceManager.loadDialect(selectedDialect);
          } catch (IOException e) {
            logger.log(MAVLINK_DIALECT_FAILED_TO_LOAD, selectedDialect, e);
          }
        }
      }
    }
    if (transactionManager != null) {
      transactionManager.onFrame(env, socketAddress);
    }
    processStreamTracker(env);
    handleEvent(env, raw, socketAddress);
  }

  private void processStreamTracker(ProcessedFrame env){
    if (mavlinkConfig.getStatusTopicNameTemplate() != null && !mavlinkConfig.getStatusTopicNameTemplate().isEmpty()) {
      int trackerKey = (env.getFrame().getSystemId() << 8) | env.getFrame().getComponentId();
      SequenceTracker tracker = sequenceTrackers.computeIfAbsent(trackerKey, ignored -> new SequenceTracker());
      SequenceResult results = tracker.accept(env.getFrame().getSequence());
      if (results.isStatusChanged()) {
        String statusTopic = computeTopicName(mavlinkConfig.getStatusTopicNameTemplate(), env.getFrame(), env.getMessageName());
        JsonObject resultsJson = gson.toJsonTree(results).getAsJsonObject();
        MessageBuilder messageBuilder = new MessageBuilder();
        messageBuilder.setQoS(qos).storeOffline(storeOffline);
        sendMessage(statusTopic, messageBuilder.setContentType("application/json").setOpaqueData(resultsJson.toString().getBytes(StandardCharsets.UTF_8)).build());
      }
    }
  }

  private void handleEvent(ProcessedFrame env, byte[] raw, String socketAddress){
    boolean allow = acceptedComponents == null || acceptedComponents.isEmpty() || acceptedComponents.containsKey(env.getFrame().getComponentId());
    allow = allow && MavlinkFeedbackTargetFilter.allow(env, mavlinkConfig);
    if (allow && allowMessageId(env.getFrame().getComponentId(), env.getFrame().getMessageId())) {
      if (mavlinkConfig.isParseToJson()) {
        Map<String, Object> parsed = env.getFields();
        JsonObject complete = MavlinkJsonEnvelopeBuilder.toJson(env.getFrame(), parsed);
        JsonObject envelope = new JsonObject();
        envelope.add(MAVLINK_NAME, complete);
        if (env.getDetections() != null && !env.getDetections().isEmpty()) {
          envelope.add("detections", gson.toJsonTree(env.getDetections()).getAsJsonArray());
        }
        raw = envelope.toString().getBytes(StandardCharsets.UTF_8);
      }
      processPacket(env.getFrame(), env.getMessageName(), raw, socketAddress);
    } else {
      handleRejectedEvents(env, raw);
    }
  }

  private void handleRejectedEvents(ProcessedFrame env, byte[] raw){
    if (mavlinkConfig.getRejectedFrameNamespace() != null && !mavlinkConfig.getRejectedFrameNamespace().isEmpty()) {
      MessageBuilder messageBuilder = new MessageBuilder();
      messageBuilder.setQoS(qos).storeOffline(storeOffline);
      if (mavlinkConfig.isIncludeRejectedFrameMetadata()) {
        JsonObject metadata = new JsonObject();
        metadata.addProperty("messageName", env.getMessageName());
        metadata.addProperty("messageId", env.getFrame().getMessageId());
        metadata.addProperty(SYSTEM_ID_KEY, env.getFrame().getSystemId());
        metadata.addProperty(COMPONENT_ID_KEY, env.getFrame().getComponentId());
        metadata.addProperty("payload", Base64.getEncoder().encodeToString(env.getFrame().getPayload()));
        metadata.addProperty(SEQUENCE_KEY, env.getFrame().getSequence());
        metadata.addProperty("signed", env.getFrame().isSigned());
        metadata.addProperty("time_ms", System.currentTimeMillis());
        messageBuilder.setOpaqueData(metadata.toString().getBytes(StandardCharsets.UTF_8));
      } else {
        messageBuilder.setOpaqueData(raw);
      }
      String topicName = computeTopicName(mavlinkConfig.getRejectedFrameNamespace(), env.getFrame(), env.getMessageName());
      sendMessage(topicName, messageBuilder.build());
    }
  }

  public boolean processPacket(@NonNull @NotNull Frame envelope, String messageName, byte[] raw, String socketAddress) {
    MessageBuilder messageBuilder = new MessageBuilder();
    Map<String, String> metaData = new HashMap<>();
    metaData.put("protocol", "MavLink");
    metaData.put("version", "" + envelope.getVersion());
    metaData.put("sessionId", session.getName());
    metaData.put("time_ms", "" + System.currentTimeMillis());

    Message message = messageBuilder.setContentType(MAVLINK_NAME).setOpaqueData(raw).setDataMap(convertToMap(envelope)).setQoS(qos).setRetain(false).setResponseTopic(outboundTopicName).setCorrelationData("ID#" + endPoint.getId() + "#" + socketAddress).storeOffline(storeOffline).setMeta(metaData).build();

    String topicName = computeTopicName(mavlinkConfig.getTopicNameTemplate(), envelope, messageName);
    sendMessage(topicName, message);
    return true;
  }

  private void sendMessage(String topicName, Message message) {
    CompletableFuture<Destination> future = session.findDestination(topicName, DestinationType.TOPIC);
    if (future == null) {
      logger.log(MAVLINK_DESTINATION_NOT_AVAILABLE, topicName);
      return;
    }

    future.whenComplete((destination, throwable) -> {
      if (throwable != null) {
        logger.log(MAVLINK_DESTINATION_LOOKUP_FAILED, topicName, throwable);
        return;
      }

      try {
        destination.storeMessage(message);
      } catch (IOException e) {
        logger.log(MAVLINK_FAILED_STORING_PACKET_MESSAGE, topicName, e.getMessage(), e);
      }
    });
  }

  @Override
  public String getName() {
    return MAVLINK_NAME;
  }

  @Override
  public String getSessionId() {
    if (session != null) {
      return session.getName();
    }
    return "waiting";
  }

  @Override
  public String getVersion() {
    return "1/2";
  }

  protected String computeTopicName(String template, Frame envelope, String messageName) {
    template = template.replace("{remoteSocket}", getRemoteSocket());
    template = template.replace("{systemName}", "" + envelope.getSystemId());
    template = template.replace("{systemId}", "" + envelope.getSystemId());
    template = template.replace("{componentId}", "" + envelope.getComponentId());
    template = template.replace("{messageId}", "" + envelope.getMessageId());
    template = template.replace("{messageName}", messageName);
    return template;
  }

  protected String getRemoteSocket() {
    return key.getRemoteAddress().getHostName() + "_" + key.getRemoteAddress().getPort();
  }

  private Map<String, TypedData> convertToMap(Frame envelope) {
    Map<String, TypedData> map = new LinkedHashMap<>();
    map.put("version", new TypedData(envelope.getVersion().toString()));
    map.put(SYSTEM_ID_KEY, new TypedData(envelope.getSystemId()));
    map.put(COMPONENT_ID_KEY, new TypedData(envelope.getComponentId()));
    map.put(SEQUENCE_KEY, new TypedData(envelope.getSequence()));
    map.put("payload", new TypedData(envelope.getPayload()));
    map.put("signed", new TypedData(envelope.isSigned()));
    return map;
  }

  public boolean allowMessageId(int componentId, int messageId) {
    if (acceptedComponents == null || acceptedComponents.isEmpty())
      return true;
    MavlinkAcceptedSourceDTO knownSource = acceptedComponents.get(componentId);
    if (knownSource == null)
      return false;
    if (knownSource.getAcceptedMessageIds().isEmpty()) {
      return mavlinkConfig.getAcceptedMessageIds().isEmpty() || mavlinkConfig.getAcceptedMessageIds().contains(messageId);
    }
    return knownSource.getAcceptedMessageIds().contains(messageId);
  }

  private static InetSocketAddress parseSocketAddress(String socketAddressText) {
    if (socketAddressText == null || socketAddressText.isBlank()) {
      throw new IllegalArgumentException("Socket address must not be null or blank");
    }

    String trimmedSocketAddress = socketAddressText.trim();

    int portSeparatorIndex = trimmedSocketAddress.lastIndexOf(':');
    if (portSeparatorIndex < 0 || portSeparatorIndex == trimmedSocketAddress.length() - 1) {
      throw new IllegalArgumentException("Socket address must include a port: " + socketAddressText);
    }

    String hostPart = trimmedSocketAddress.substring(0, portSeparatorIndex);
    String portPart = trimmedSocketAddress.substring(portSeparatorIndex + 1);

    if (hostPart.startsWith("/")) {
      hostPart = hostPart.substring(1);
    }

    int slashIndex = hostPart.indexOf('/');
    if (slashIndex >= 0) {
      hostPart = hostPart.substring(0, slashIndex);
    }

    if (hostPart.isBlank()) {
      throw new IllegalArgumentException("Socket address must include a host: " + socketAddressText);
    }

    int port = Integer.parseInt(portPart);

    return new InetSocketAddress(hostPart, port);
  }


  private void startHeartbeatIfConfigured() {
    if (heartbeatEmitter == null || heartbeatFuture != null) {
      return;
    }

    long intervalSeconds = Math.max(1, mavlinkConfig.getHeartbeatIntervalSeconds());
    heartbeatFuture = SimpleTaskScheduler.getInstance().scheduleAtFixedRate(heartbeatEmitter, intervalSeconds, intervalSeconds, TimeUnit.SECONDS);
  }

  private void stopHeartbeat() {
    ScheduledFuture<?> future = heartbeatFuture;
    heartbeatFuture = null;
    if (future != null) {
      future.cancel(false);
    }
  }

  private void overrideSequence(JsonObject input, int system, int component) {
    JsonObject header = input.getAsJsonObject(HEADER_KEY);
    if (header == null) {
      header = new JsonObject();
      input.add(HEADER_KEY, header);
    }
    header.addProperty(SEQUENCE_KEY, nextSequence());

    header.addProperty(SYSTEM_ID_KEY, system);
    header.addProperty(COMPONENT_ID_KEY, component);
  }

  public int nextSequence() {
    return sequenceCounter.getAndUpdate(value -> (value + 1) & 0xff);
  }

  private void validateOutboundHeader(JsonObject input) {
    JsonObject header = input.getAsJsonObject(HEADER_KEY);
    if (header == null) {
      throw new IllegalArgumentException("Missing MAVLink header");
    }

    int systemId = getRequiredUnsignedByte(header, SYSTEM_ID_KEY);
    int componentId = getRequiredUnsignedByte(header, COMPONENT_ID_KEY);

    if (systemId == 0 || componentId == 0) {
      throw new IllegalArgumentException("Invalid MAVLink sender identity " + systemId + "/" + componentId);
    }
  }

  private int getRequiredUnsignedByte(JsonObject object, String fieldName) {
    if (!object.has(fieldName) || object.get(fieldName).isJsonNull()) {
      throw new IllegalArgumentException("Missing MAVLink header field '" + fieldName + "'");
    }

    int value = object.get(fieldName).getAsInt();
    if (value < 0 || value > 255) {
      throw new IllegalArgumentException("Invalid MAVLink header field '" + fieldName + "': " + value);
    }

    return value;
  }
}


/**
 * Separates MAVLink transaction status delivery from the network reader and engine
 * delivery call stacks. Each protocol instance has its own ordered, bounded queue.
 */
final class MavlinkTransactionStatusDispatcher implements AutoCloseable {
  private static final int QUEUE_CAPACITY = 256;
  private static final long SHUTDOWN_TIMEOUT_SECONDS = 5;

  private volatile Thread worker;
  private final ThreadPoolExecutor executor = new ThreadPoolExecutor(
      1, 1, 0L, TimeUnit.MILLISECONDS, new ArrayBlockingQueue<>(QUEUE_CAPACITY),
      task -> {
        Thread thread = new Thread(task, "mavlink-transaction-status");
        thread.setDaemon(true);
        worker = thread;
        return thread;
      }, new ThreadPoolExecutor.AbortPolicy());

  void dispatch(Runnable task) {
    executor.execute(task);
  }

  @Override
  public void close() {
    executor.shutdown();
    if (Thread.currentThread() == worker) {
      return;
    }
    try {
      if (!executor.awaitTermination(SHUTDOWN_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
        executor.shutdownNow();
      }
    } catch (InterruptedException exception) {
      Thread.currentThread().interrupt();
      executor.shutdownNow();
    }
  }
}
