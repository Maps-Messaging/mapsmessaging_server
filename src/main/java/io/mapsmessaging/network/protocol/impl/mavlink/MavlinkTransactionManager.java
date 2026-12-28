/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 *
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 * (the "License"); you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at:
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *     https://commonsclause.com/
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package io.mapsmessaging.network.protocol.impl.mavlink;

import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_CANCELLED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_CONNECTION_CLOSED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_FAILED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_REJECTED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_RETRYING;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_SEND_FAILED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_STATUS_PUBLISH_FAILED;
import static io.mapsmessaging.logging.ServerLogMessages.MAVLINK_TRANSACTION_TIMED_OUT;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import io.mapsmessaging.dto.rest.config.protocol.impl.MavlinkConfigDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.mavlink.ProcessedFrame;
import io.mapsmessaging.network.protocol.impl.mavlink.messages.MavlinkCommandInt;
import io.mapsmessaging.network.protocol.impl.mavlink.messages.MavlinkCommandLong;
import io.mapsmessaging.network.protocol.impl.mavlink.messages.MavlinkMissionCount;
import io.mapsmessaging.network.protocol.impl.mavlink.messages.MavlinkMissionItemInt;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/**
 * MAVLink wire transaction state for one protocol connection. An engine command is accepted
 * through the existing outbound subscription; the twin never owns a protocol sender.
 *
 * <p>Native MAVLink command messages and mission-item arrays use protocol-owned transactions.
 * Other single-frame outbound messages retain their existing one-way send path.
 */
final class MavlinkTransactionManager implements AutoCloseable {

  static final int DEFAULT_MAX_RETRIES = 6;
  static final long DEFAULT_ACK_TIMEOUT_MILLIS = 5_000L;

  private static final Logger logger = LoggerFactory.getLogger(MavlinkTransactionManager.class);
  private static final Gson AUDIT_GSON = GsonFactory.createStrictJsonWithSafeFloats();
  private static final int MAX_RECENT_RESULTS = 128;
  private static final String MESSAGES_KEY = "messages";
  private static final String HEADER_KEY = "header";
  private static final String PAYLOAD_KEY = "payload";
  private static final String TRANSACTION_ID_KEY = "transactionId";
  private static final String STATUS_TOPIC_KEY = "statusTopic";
  private static final String OPERATION_KEY = "operation";
  private static final String MISSION_DOWNLOAD_OPERATION = "MISSION_DOWNLOAD";
  private static final String MISSION_UPLOAD_OPERATION = "MISSION_UPLOAD";
  private static final String COMMAND_OPERATION = "COMMAND";
  private static final String PACKET_OPERATION = "PACKET";
  private static final String FAILED_STATUS = "FAILED";
  private static final String COMPLETED_STATUS = "COMPLETED";
  private static final String TIMED_OUT_STATUS = "TIMED_OUT";
  private static final String CANCELLED_STATUS = "CANCELLED";
  private static final String CLOSED_STATUS = "CLOSED";


  private final MavlinkWireSender wireSender;
  private final MavlinkStatusPublisher statusPublisher;
  private final String defaultStatusTopic;
  private final int targetSystem;
  private final MavlinkConfigDTO localIdentity;
  private final boolean verifySourceAddress;
  private final Map<String, MavlinkTerminalResult> recentResults = new LinkedHashMap<>();
  private final Map<Integer, MavlinkAutopilot> autopilots = new LinkedHashMap<>();
  private MavlinkTransaction active;
  private boolean closed;

  MavlinkTransactionManager(MavlinkWireSender wireSender, MavlinkStatusPublisher statusPublisher, String defaultStatusTopic, int targetSystem, MavlinkConfigDTO localIdentity) {
    this(wireSender, statusPublisher, defaultStatusTopic, targetSystem, localIdentity, false);
  }

  MavlinkTransactionManager(MavlinkWireSender wireSender, MavlinkStatusPublisher statusPublisher, String defaultStatusTopic, int targetSystem, MavlinkConfigDTO localIdentity,
      boolean verifySourceAddress) {
    this.wireSender = Objects.requireNonNull(wireSender);
    this.statusPublisher = Objects.requireNonNull(statusPublisher);
    this.defaultStatusTopic = defaultStatusTopic;
    this.targetSystem = targetSystem;
    this.localIdentity = Objects.requireNonNull(localIdentity);
    this.verifySourceAddress = verifySourceAddress;
  }

  synchronized void submitNative(JsonElement input, String destination) {
    JsonObject request = normaliseNativeRequest(input, destination);
    if (request != null) {
      submit(request, destination);
    }
  }

  private JsonObject normaliseNativeRequest(JsonElement input, String destination) {
    JsonObject request;
    if (input.isJsonArray()) {
      request = new JsonObject();
      request.add(MESSAGES_KEY, input.deepCopy());
    } else if (input.isJsonObject()) {
      JsonObject object = input.getAsJsonObject();
      if (object.has(OPERATION_KEY)) {
        reject(defaultStatusTopic, null, null, destination, "Unsupported operation envelope; submit MAVLink JSON directly");
        return null;
      }
      if (object.has(HEADER_KEY)) {
        request = new JsonObject();
        JsonArray messages = new JsonArray();
        JsonObject packet = object.deepCopy();
        packet.remove(TRANSACTION_ID_KEY);
        packet.remove(STATUS_TOPIC_KEY);
        messages.add(packet);
        request.add(MESSAGES_KEY, messages);
        if (object.has(TRANSACTION_ID_KEY)) {
          request.add(TRANSACTION_ID_KEY, object.get(TRANSACTION_ID_KEY).deepCopy());
        }
        if (object.has(STATUS_TOPIC_KEY)) {
          request.add(STATUS_TOPIC_KEY, object.get(STATUS_TOPIC_KEY).deepCopy());
        }
      } else {
        request = object.deepCopy();
      }
    } else {
      reject(defaultStatusTopic, null, null, destination, "Expected MAVLink JSON message or mission item array");
      return null;
    }
    return request;
  }

  private void submit(JsonObject request, String destination) {
    String id = null;
    String topic = defaultStatusTopic;
    String operation = null;
    String fingerprint;
    try {
      id = text(request, TRANSACTION_ID_KEY, null);
      topic = text(request, STATUS_TOPIC_KEY, defaultStatusTopic);
      operation = inferOperation(request);
      if (id == null || id.isBlank()) {
        id = UUID.randomUUID().toString();
      }
      fingerprint = fingerprint(request, destination);
    } catch (RuntimeException exception) {
      reject(topic, id, operation, destination, "Invalid transaction request: " + exception.getMessage());
      return;
    }
    if (id == null || id.isBlank()) {
      reject(topic, id, operation, destination, "Missing transactionId");
      return;
    }
    if (active != null && active.id.equals(id)) {
      if (!active.fingerprint.equals(fingerprint)) {
        reject(topic, id, operation, destination, "Transaction ID reused with different request");
      } else {
        publish(active, active.status, null);
      }
      return;
    }
    MavlinkTerminalResult previous = recentResults.get(id);
    if (previous != null) {
      if (!previous.fingerprint().equals(fingerprint)) {
        reject(topic, id, operation, destination, "Transaction ID reused with different request");
      } else {
        publish(previous.topic(), id, previous.status(), previous.reason(), previous.attempts(), previous.retries(), previous.requested(),
            previous.system(), previous.component(), previous.total(), previous.lastSent(), previous.lastResponse());
      }
      return;
    }
    if (closed) {
      reject(topic, id, operation, destination, "Protocol connection is closed");
      return;
    }
    if (active != null) {
      reject(topic, id, operation, destination, "Another transaction is active");
      return;
    }

    try {
      MavlinkTransaction transaction = prepare(request, destination, topic, id, operation);
      transaction.fingerprint = fingerprint;
      active = transaction;
      publish(transaction, "QUEUED", null);
      send(transaction, 0);
    } catch (RuntimeException exception) {
      reject(topic, id, operation, destination, exception.getMessage());
    }
  }

  synchronized void cancelRequest(JsonObject request, String destination) {
    JsonElement element = request.get(TRANSACTION_ID_KEY);
    if (request.size() != 1 || element == null || !element.isJsonPrimitive()
        || !element.getAsJsonPrimitive().isString() || element.getAsString().isBlank()) {
      reject(defaultStatusTopic, null, null, destination, "Cancellation requires only a nonblank transactionId");
      return;
    }
    cancel(element.getAsString(), destination);
  }

  synchronized void cancel(String id, String destination) {
    if (active != null && active.id.equals(id) && samePeer(active.destination, destination)) {
      finish(active, CANCELLED_STATUS, "Cancelled by requester");
    } else {
      reject(defaultStatusTopic, id, null, destination, "No matching active transaction for destination");
    }
  }

  private static String inferOperation(JsonObject request) {
    JsonElement element = request.get(MESSAGES_KEY);
    if (element == null || !element.isJsonArray() || element.getAsJsonArray().size() == 0) {
      throw new IllegalArgumentException("MAVLink message or mission item array is required");
    }
    JsonArray messages = element.getAsJsonArray();
    JsonElement first = messages.get(0);
    if (!first.isJsonObject() || !first.getAsJsonObject().has(HEADER_KEY)) {
      throw new IllegalArgumentException("Each MAVLink item requires a header");
    }
    int firstMessageId = messageId(first.getAsJsonObject());
    if (firstMessageId == MavlinkMissionDownload.REQUEST_LIST && request.has("expectedMissionItems")) {
      return MISSION_DOWNLOAD_OPERATION;
    }
    if (firstMessageId == MavlinkMissionItemInt.MESSAGE_ID_MISSION_ITEM_INT
        || firstMessageId == MavlinkMissionCount.MESSAGE_ID_MISSION_COUNT) {
      return MISSION_UPLOAD_OPERATION;
    }
    if (messages.size() == 1 && (firstMessageId == MavlinkCommandLong.MESSAGE_ID_COMMAND_LONG
        || firstMessageId == MavlinkCommandInt.MESSAGE_ID_COMMAND_INT)) {
      return COMMAND_OPERATION;
    }
    return PACKET_OPERATION;
  }

  private MavlinkTransaction prepare(JsonObject request, String destination, String topic, String id, String operation) {
    int localSystem;
    int localComponent;
    synchronized (localIdentity) {
      if (!localIdentity.hasLocalMavlinkIdentity()) {
        throw new IllegalArgumentException("MAVLink endpoint is listen-only");
      }
      localSystem = localIdentity.getSystemId();
      localComponent = localIdentity.getComponentId();
    }
    List<JsonObject> messages = parseMessages(request);
    prependMissionCount(messages, operation);
    JsonObject firstPayload = messages.getFirst().getAsJsonObject(PAYLOAD_KEY);
    int system = PACKET_OPERATION.equals(operation) ? integer(firstPayload, "target_system", targetSystem) : requiredInt(firstPayload, "target_system");
    int component = PACKET_OPERATION.equals(operation) ? integer(firstPayload, "target_component", 0) : requiredInt(firstPayload, "target_component");
    if (system < 0 || system > 255 || component < 0 || component > 255 || (!PACKET_OPERATION.equals(operation) && system == 0)
        || (targetSystem > 0 && system != 0 && system != targetSystem)) {
      throw new IllegalArgumentException("Invalid MAVLink transaction target");
    }

    boolean download = MISSION_DOWNLOAD_OPERATION.equals(operation);
    if (!download) {
      validateOperationMessages(messages, operation, system, component);
    }
    MavlinkMissionTransferPolicy policy = download || MISSION_UPLOAD_OPERATION.equals(operation)
        ? MavlinkMissionTransferPolicy.resolve(localIdentity, autopilots.getOrDefault(system, MavlinkAutopilot.GENERIC)) : null;
    MavlinkTransaction transaction = new MavlinkTransaction(id, topic, operation, destination, List.copyOf(messages), system, component,
        integer(firstPayload, "mission_type", 0), localSystem, localComponent, policy);
    if (download) {
      transaction.download = new MavlinkMissionDownload(transaction, request.get("expectedMissionItems"));
    }
    configureExpectedResponses(transaction, messages, operation);
    return transaction;
  }

  private static List<JsonObject> parseMessages(JsonObject request) {
    JsonElement element = request.get(MESSAGES_KEY);
    if (element == null || !element.isJsonArray()) {
      throw new IllegalArgumentException("Transaction requires an array of MAVLink messages");
    }
    JsonArray input = element.getAsJsonArray();
    List<JsonObject> messages = new ArrayList<>(input.size());
    for (JsonElement item : input) {
      if (!item.isJsonObject()) {
        throw new IllegalArgumentException("Each MAVLink message must be an object");
      }
      JsonObject packet = item.getAsJsonObject();
      if (!packet.has(HEADER_KEY) || !packet.get(HEADER_KEY).isJsonObject() || !packet.has(PAYLOAD_KEY) || !packet.get(PAYLOAD_KEY).isJsonObject()) {
        throw new IllegalArgumentException("Each MAVLink message requires header and payload");
      }
      messages.add(packet.deepCopy());
    }
    if (messages.isEmpty()) {
      throw new IllegalArgumentException("Transaction contains no MAVLink messages");
    }
    return messages;
  }

  private static void prependMissionCount(List<JsonObject> messages, String operation) {
    if (MISSION_UPLOAD_OPERATION.equals(operation)
        && messageId(messages.getFirst()) == MavlinkMissionItemInt.MESSAGE_ID_MISSION_ITEM_INT) {
      JsonObject first = messages.getFirst();
      JsonObject firstPayload = first.getAsJsonObject(PAYLOAD_KEY);
      JsonObject count = new JsonObject();
      JsonObject header = first.getAsJsonObject(HEADER_KEY).deepCopy();
      header.addProperty("messageId", MavlinkMissionCount.MESSAGE_ID_MISSION_COUNT);
      JsonObject payload = new JsonObject();
      payload.addProperty("target_system", requiredInt(firstPayload, "target_system"));
      payload.addProperty("target_component", requiredInt(firstPayload, "target_component"));
      payload.addProperty("count", messages.size());
      payload.addProperty("mission_type", integer(firstPayload, "mission_type", 0));
      count.add(HEADER_KEY, header);
      count.add(PAYLOAD_KEY, payload);
      messages.add(0, count);
    }
  }

  private static void validateOperationMessages(List<JsonObject> messages, String operation, int system, int component) {
    JsonObject firstPayload = messages.getFirst().getAsJsonObject(PAYLOAD_KEY);
    if (PACKET_OPERATION.equals(operation)) {
      if (messages.size() != 1) {
        throw new IllegalArgumentException("PACKET requires exactly one MAVLink message");
      }
    } else if (COMMAND_OPERATION.equals(operation)) {
      if (messages.size() != 1 || (messageId(messages.getFirst()) != MavlinkCommandLong.MESSAGE_ID_COMMAND_LONG
          && messageId(messages.getFirst()) != MavlinkCommandInt.MESSAGE_ID_COMMAND_INT)) {
        throw new IllegalArgumentException("COMMAND requires exactly one COMMAND_LONG/COMMAND_INT");
      }
      requiredInt(firstPayload, "command");
    } else {
      if (messageId(messages.getFirst()) != MavlinkMissionCount.MESSAGE_ID_MISSION_COUNT
          || requiredInt(firstPayload, "count") != messages.size() - 1) {
        throw new IllegalArgumentException("Mission must start with matching MISSION_COUNT");
      }
      int missionType = integer(firstPayload, "mission_type", 0);
      for (int i = 1; i < messages.size(); i++) {
        JsonObject packet = messages.get(i);
        JsonObject payload = packet.getAsJsonObject(PAYLOAD_KEY);
        if (messageId(packet) != MavlinkMissionItemInt.MESSAGE_ID_MISSION_ITEM_INT
            || requiredInt(payload, "seq") != i - 1
            || requiredInt(payload, "target_system") != system
            || requiredInt(payload, "target_component") != component
            || integer(payload, "mission_type", 0) != missionType) {
          throw new IllegalArgumentException("Invalid mission item at index " + (i - 1));
        }
      }
    }
  }

  private static void configureExpectedResponses(MavlinkTransaction transaction, List<JsonObject> messages, String operation) {
    if (COMMAND_OPERATION.equals(operation)) {
      JsonObject payload = messages.getFirst().getAsJsonObject(PAYLOAD_KEY);
      int command = requiredInt(payload, "command");
      if (command == 224) {
        float sequence = payload.has("param1") ? payload.get("param1").getAsFloat() : -1f;
        if (!Float.isFinite(sequence) || sequence < -1 || sequence > 65535 || (sequence >= 0 && sequence != Math.floor(sequence))) {
          throw new IllegalArgumentException("Invalid MAVLink current mission sequence");
        }
        transaction.expectedMissionSequence = sequence >= 0 ? (int) sequence : -1;
      } else if (command == 512) {
        float requested = payload.has("param1") ? payload.get("param1").getAsFloat() : -1f;
        if (!Float.isFinite(requested) || requested < 0 || requested != Math.floor(requested) || requested > 16777215) {
          throw new IllegalArgumentException("MAV_CMD_REQUEST_MESSAGE requires a valid message id in param1");
        }
        transaction.requestedMessageId = (int) requested;
      }
    }
  }

  synchronized void onFrame(ProcessedFrame received) {
    onFrame(received, null);
  }

  synchronized void onFrame(ProcessedFrame received, String sourceAddress) {
    if (closed || received == null || !received.isValid()) {
      return;
    }
    if (received.getFrame().getMessageId() == 0) {
      int system = received.getFrame().getSystemId();
      int autopilot = integer(received.getFields(), "autopilot", -1);
      // Components such as cameras report MAV_AUTOPILOT_INVALID (8). Keep the flight controller's identity.
      if (system > 0 && (targetSystem == 0 || targetSystem == system) && autopilot >= 0 && autopilot != 8) {
        autopilots.put(system, MavlinkAutopilot.fromHeartbeat(autopilot));
      }
    }
    MavlinkTransaction transaction = active;
    if (transaction == null || (verifySourceAddress && !samePeer(transaction.destination, sourceAddress))) {
      return;
    }
    int sourceSystem = received.getFrame().getSystemId();
    int sourceComponent = received.getFrame().getComponentId();
    if (sourceSystem != transaction.system || (transaction.component != 0 && sourceComponent != transaction.component)) {
      return;
    }
    int id = received.getFrame().getMessageId();
    if (COMMAND_OPERATION.equals(transaction.operation)) {
      handleCommandFrame(transaction, received, id);
    } else if (transaction.download != null) {
      handleDownloadFrame(transaction, received, id);
    } else {
      handleMissionFrame(transaction, received, id);
    }
  }

  private void handleCommandFrame(MavlinkTransaction transaction, ProcessedFrame received, int id) {
    if (transaction.expectedMissionSequence >= 0 && id == 42
        && integer(received.getFields(), "seq", -1) == transaction.expectedMissionSequence) {
      transaction.lastResponse = responseEvidence(received);
      transaction.missionCurrentSeen = true;
      if (transaction.commandAccepted || transaction.commandInProgress) {
        finish(transaction, COMPLETED_STATUS, null);
      }
      return;
    }
    if (transaction.requestedMessageId >= 0 && id == transaction.requestedMessageId) {
      transaction.lastResponse = responseEvidence(received);
      transaction.requestedMessageSeen = true;
      if (transaction.commandAccepted || transaction.commandInProgress) {
        finish(transaction, COMPLETED_STATUS, null);
      }
      return;
    }
    if (id != MavlinkMessageIds.COMMAND_ACK
        || integer(received.getFields(), "command", -1)
            != requiredInt(transaction.messages.getFirst().getAsJsonObject(PAYLOAD_KEY), "command")
        || !ackTargetMatches(received, transaction)) {
      return;
    }
    transaction.lastResponse = responseEvidence(received);
    int result = integer(received.getFields(), "result", -1);
    if (result == 5) {
      transaction.commandInProgress = true;
      scheduleTimeout(transaction);
      publish(transaction, "IN_PROGRESS", null);
    } else if (result == 0) {
      transaction.commandAccepted = true;
      boolean awaitingMissionCurrent = transaction.expectedMissionSequence >= 0 && !transaction.missionCurrentSeen;
      boolean awaitingRequestedMessage = transaction.requestedMessageId >= 0 && !transaction.requestedMessageSeen;
      if (awaitingMissionCurrent || awaitingRequestedMessage) {
        scheduleTimeout(transaction);
        publish(transaction, "WAITING_FOR_RESPONSE", null);
      } else {
        finish(transaction, COMPLETED_STATUS, null);
      }
    } else {
      finish(transaction, FAILED_STATUS, "COMMAND_ACK result " + result);
    }
  }

  private void handleDownloadFrame(MavlinkTransaction transaction, ProcessedFrame received, int id) {
    if (!ackTargetMatches(received, transaction) || integer(received.getFields(), "mission_type", 0) != 0) {
      return;
    }
    MavlinkMissionDownload download = transaction.download;
    if (id == MavlinkMessageIds.MISSION_ACK) {
      // A delayed upload ACK cannot establish the contents of the stored mission.
      if (integer(received.getFields(), "type", -1) != 0) {
        finish(transaction, FAILED_STATUS, "Mission download rejected");
      }
      return;
    }
    if (id == MavlinkMissionCount.MESSAGE_ID_MISSION_COUNT && download.waitingForCount()) {
      int count = integer(received.getFields(), "count", -1);
      if (count < 0 || count > 65535) {
        return;
      }
      transaction.lastResponse = responseEvidence(received);
      if (count != download.expected) {
        sendDownloadAck(transaction, false);
        return;
      }
      download.start();
    } else if (id == MavlinkMissionItemInt.MESSAGE_ID_MISSION_ITEM_INT && !download.waitingForCount()
        && integer(received.getFields(), "seq", -1) == download.next) {
      transaction.lastResponse = responseEvidence(received);
      download.preserveNaN(received.getFields(), transaction.lastResponse.getAsJsonObject(PAYLOAD_KEY));
      transaction.requested.set(download.next++);
      if (download.next == download.expected) {
        sendDownloadAck(transaction, true);
        return;
      }
    } else {
      return;
    }
    download.retries = 0;
    send(transaction, 0);
  }

  private void sendDownloadAck(MavlinkTransaction transaction, boolean complete) {
    try {
      transmit(transaction, transaction.download.ack(complete));
    } catch (Exception failure) {
      finish(transaction, FAILED_STATUS, "Unable to acknowledge mission download");
      return;
    }
    finish(transaction, complete ? COMPLETED_STATUS : "MISMATCH", complete ? null : "Stored mission item count differs");
  }

  private void handleMissionFrame(MavlinkTransaction transaction, ProcessedFrame received, int id) {
    if (id == MavlinkMessageIds.MISSION_REQUEST || id == MavlinkMessageIds.MISSION_REQUEST_INT) {
      if (!ackTargetMatches(received, transaction) || integer(received.getFields(), "mission_type", 0) != transaction.missionType) {
        return;
      }
      int sequence = integer(received.getFields(), "seq", -1);
      if (sequence < 0 || sequence >= transaction.messages.size() - 1) {
        // A delayed or corrupt request must not abort an otherwise recoverable upload.
        return;
      }
      // Ignore stale requests from an earlier upload until this upload starts at item zero.
      if (transaction.requested.isEmpty() && sequence != 0) {
        return;
      }
      transaction.lastResponse = responseEvidence(received);
      send(transaction, sequence + 1);
      if (active == transaction) {
        transaction.requested.set(sequence);
        publish(transaction, "UPLOADING", null);
      }
    } else if (id == MavlinkMessageIds.MISSION_ACK && ackTargetMatches(received, transaction)
        && integer(received.getFields(), "mission_type", 0) == transaction.missionType) {
      transaction.lastResponse = responseEvidence(received);
      int result = integer(received.getFields(), "type", -1);
      if (result == 13) { // Await the corrected request without extending the current deadline.
        return;
      }
      if (result == 0 && transaction.requested.cardinality() == transaction.messages.size() - 1) {
        finish(transaction, COMPLETED_STATUS, null);
      } else if (result == 1 && transaction.finalAckRetries > 0) {
        // ArduPilot may reject a duplicate final item after committing the original upload.
        finish(transaction, TIMED_OUT_STATUS, "Final mission item retry rejected; upload outcome unknown");
      } else if (result == 0) {
        finish(transaction, FAILED_STATUS, "Mission accepted before every item was requested");
      } else {
        finish(transaction, FAILED_STATUS, "MISSION_ACK result " + result);
      }
    }
  }

  private boolean ackTargetMatches(ProcessedFrame received, MavlinkTransaction transaction) {
    int target = integer(received.getFields(), "target_system", 0);
    int component = integer(received.getFields(), "target_component", 0);
    return (target == 0 || transaction.localSystem == 0 || target == transaction.localSystem)
        && (component == 0 || transaction.localComponent == 0 || component == transaction.localComponent);
  }

  private void transmit(MavlinkTransaction transaction, JsonObject packet) throws Exception {
    if (!localIdentity.matchesLocalMavlinkIdentity(transaction.localSystem, transaction.localComponent)) {
      throw new IllegalStateException("MAVLink local identity changed during transaction");
    }
    wireSender.send(packet.deepCopy(), transaction.destination);
    transaction.lastSent = packet.deepCopy();
    transaction.attempts++;
  }

  private void send(MavlinkTransaction transaction, int index) {
    try {
      transmit(transaction, transaction.download == null ? transaction.messages.get(index) : transaction.download.request());
      transaction.lastIndex = index;
      if (PACKET_OPERATION.equals(transaction.operation)) {
        finish(transaction, "SENT", null);
        return;
      }
      scheduleTimeout(transaction);
      if (transaction.download != null) {
        publish(transaction, transaction.download.retries == 0 ? "DOWNLOADING" : "RETRYING", null);
        return;
      }
      publish(transaction, MISSION_UPLOAD_OPERATION.equals(transaction.operation) ? "WAITING_FOR_MISSION_REQUEST" : "WAITING_FOR_ACK", null);
    } catch (Exception exception) {
      logger.log(MAVLINK_TRANSACTION_SEND_FAILED, transaction.id, transaction.operation, transaction.destination, exception);
      finish(transaction, FAILED_STATUS, "MAVLink transmission failed: " + exception.getMessage());
    }
  }

  private void scheduleTimeout(MavlinkTransaction transaction) {
    if (transaction.future != null) {
      transaction.future.cancel(false);
    }
    long generation = ++transaction.generation;
    long timeoutMillis = transaction.missionPolicy != null ? transaction.missionPolicy.ackTimeoutMillis() : DEFAULT_ACK_TIMEOUT_MILLIS;
    transaction.future = SimpleTaskScheduler.getInstance().schedule(() -> timeout(transaction, generation), timeoutMillis, TimeUnit.MILLISECONDS);
  }

  private synchronized void timeout(MavlinkTransaction transaction, long generation) {
    if (active != transaction || transaction.generation != generation) {
      return;
    }
    if (transaction.download != null) {
      if (transaction.download.retries >= transaction.missionPolicy.countRetries()) {
        finish(transaction, TIMED_OUT_STATUS, "Mission download timed out");
      } else {
        transaction.download.retries++;
        transaction.retries++;
        send(transaction, 0);
      }
      return;
    }
    boolean upload = MISSION_UPLOAD_OPERATION.equals(transaction.operation);
    if (upload && !transaction.requested.isEmpty()) {
      retryFinalAck(transaction);
      return;
    }
    int limit = upload ? transaction.missionPolicy.countRetries() : DEFAULT_MAX_RETRIES;
    if (transaction.retries >= limit) {
      finish(transaction, TIMED_OUT_STATUS, "MAVLink response timeout");
      return;
    }
    if (COMMAND_OPERATION.equals(transaction.operation) && (transaction.commandInProgress || transaction.commandAccepted)) {
      finish(transaction, TIMED_OUT_STATUS, transaction.commandAccepted
          ? "MAVLink command accepted but expected response not observed; outcome unknown"
          : "Command progress stopped; outcome unknown");
      return;
    }
    transaction.retries++;
    logger.log(MAVLINK_TRANSACTION_RETRYING, transaction.id, transaction.retries, limit, transaction.operation, transaction.destination);
    publish(transaction, "RETRYING", null);
    if (COMMAND_OPERATION.equals(transaction.operation) && messageId(transaction.messages.getFirst()) == MavlinkCommandLong.MESSAGE_ID_COMMAND_LONG) {
      JsonObject payload = transaction.messages.getFirst().getAsJsonObject(PAYLOAD_KEY);
      payload.addProperty("confirmation", integer(payload, "confirmation", 0) + 1);
    }
    // Before the first vehicle request, retry MISSION_COUNT. Never send an unsolicited mission item.
    send(transaction, MISSION_UPLOAD_OPERATION.equals(transaction.operation) ? 0 : transaction.lastIndex);
  }

  private void retryFinalAck(MavlinkTransaction transaction) {
    int lastItem = transaction.messages.size() - 1; // Index zero holds MISSION_COUNT.
    int limit = transaction.missionPolicy.finalAckRetries();
    if (transaction.missionType != 0 || transaction.requested.cardinality() != lastItem || transaction.finalAckRetries >= limit) {
      finish(transaction, TIMED_OUT_STATUS, "Mission request or final acknowledgement not received; upload outcome unknown");
      return;
    }
    // A duplicate request may have made lastIndex point to an earlier item.
    transaction.finalAckRetries++;
    transaction.retries++;
    logger.log(MAVLINK_TRANSACTION_RETRYING, transaction.id, transaction.finalAckRetries, limit, transaction.operation, transaction.destination);
    publish(transaction, "RETRYING", null);
    send(transaction, lastItem);
  }

  private void finish(MavlinkTransaction transaction, String status, String reason) {
    if (active != transaction) {
      return;
    }
    active = null;
    if (transaction.future != null) {
      transaction.future.cancel(false);
    }
    int total = totalItems(transaction);
    recentResults.put(transaction.id, new MavlinkTerminalResult(transaction.topic, status, reason, transaction.attempts, transaction.retries,
        transaction.requested.cardinality(), transaction.operation, transaction.system, transaction.component, total, transaction.fingerprint,
        transaction.lastSent == null ? null : transaction.lastSent.deepCopy(),
        transaction.lastResponse == null ? null : transaction.lastResponse.deepCopy()));
    if (recentResults.size() > MAX_RECENT_RESULTS) {
      recentResults.remove(recentResults.keySet().iterator().next());
    }
    switch (status) {
      case FAILED_STATUS -> {
        // The endpoint failure already logs the original exception and context.
        if (reason == null || !reason.startsWith("MAVLink transmission failed: ")) {
          logger.log(MAVLINK_TRANSACTION_FAILED, transaction.id, transaction.operation, transaction.destination, reason);
        }
      }
      case TIMED_OUT_STATUS -> logger.log(MAVLINK_TRANSACTION_TIMED_OUT, transaction.id, transaction.operation, transaction.destination,
          transaction.attempts, transaction.retries, reason);
      case CANCELLED_STATUS -> logger.log(MAVLINK_TRANSACTION_CANCELLED, transaction.id, transaction.operation, transaction.destination);
      case CLOSED_STATUS -> logger.log(MAVLINK_TRANSACTION_CONNECTION_CLOSED, transaction.id, transaction.operation, transaction.destination);
      default -> {
        // Successful completion and normal packet progress are reported through status events only.
      }
    }
    publish(transaction, status, reason);
  }

  private void reject(String topic, String id, String operation, String destination, String reason) {
    logger.log(MAVLINK_TRANSACTION_REJECTED, id, operation, destination, reason);
    publish(topic, id, "REJECTED", reason, 0, 0, 0, 0, 0, 0);
  }

  private static int totalItems(MavlinkTransaction transaction) {
    if (transaction.download != null) {
      return transaction.download.expected;
    }
    return transaction.messages.size() - (MISSION_UPLOAD_OPERATION.equals(transaction.operation) ? 1 : 0);
  }

  private void publish(MavlinkTransaction transaction, String status, String reason) {
    transaction.status = status;
    publish(transaction.topic, transaction.id, status, reason, transaction.attempts,
        transaction.retries, transaction.requested.cardinality(),
        transaction.system, transaction.component, totalItems(transaction),
        transaction.lastSent, transaction.lastResponse);
  }

  private void publish(String topic, String id, String status, String reason,
      int attempts, int retries, int requested,
      int system, int component, int total) {
    publish(topic, id, status, reason, attempts, retries, requested, system, component, total, null, null);
  }

  private void publish(String topic, String id, String status, String reason,
      int attempts, int retries, int requested,
      int system, int component, int total, JsonObject lastSent, JsonObject lastResponse) {
    if (topic == null || topic.isBlank()) {
      return;
    }
    JsonObject event = new JsonObject();
    if (id != null) {
      event.addProperty(TRANSACTION_ID_KEY, id);
    }
    event.addProperty("status", status);
    event.addProperty("attempts", attempts);
    event.addProperty("retryCount", retries);
    event.addProperty("requestedItems", requested);
    event.addProperty("totalItems", total);
    if (system > 0) {
      event.addProperty("systemId", system);
      event.addProperty("componentId", component);
    }
    if (reason != null) {
      event.addProperty("reason", reason);
    }
    if (lastSent != null) {
      event.add("lastSent", lastSent.deepCopy());
    }
    if (lastResponse != null) {
      event.add("lastResponse", lastResponse.deepCopy());
    }
    try {
      statusPublisher.publish(topic, event);
    } catch (RuntimeException exception) {
      logger.log(MAVLINK_TRANSACTION_STATUS_PUBLISH_FAILED, topic, exception);
    }
  }

  private static JsonObject responseEvidence(ProcessedFrame received) {
    JsonObject evidence = new JsonObject();
    JsonObject header = new JsonObject();
    header.addProperty("messageId", received.getFrame().getMessageId());
    header.addProperty("systemId", received.getFrame().getSystemId());
    header.addProperty("componentId", received.getFrame().getComponentId());
    evidence.add(HEADER_KEY, header);
    evidence.add(PAYLOAD_KEY, AUDIT_GSON.toJsonTree(received.getFields()));
    return evidence;
  }

  private static int messageId(JsonObject message) {
    return requiredInt(message.getAsJsonObject(HEADER_KEY), "messageId");
  }

  private static int requiredInt(JsonObject object, String name) {
    if (object == null || !object.has(name) || object.get(name).isJsonNull()) {
      throw new IllegalArgumentException("Missing MAVLink field " + name);
    }
    return object.get(name).getAsInt();
  }

  private static int integer(JsonObject object, String name, int fallback) {
    return object != null && object.has(name) && !object.get(name).isJsonNull() ? object.get(name).getAsInt() : fallback;
  }

  private static int integer(java.util.Map<String, Object> map, String name, int fallback) {
    Object value = map.get(name);
    return value instanceof Number number ? number.intValue() : fallback;
  }

  private static String text(JsonObject object, String name, String fallback) {
    return object.has(name) && !object.get(name).isJsonNull() ? object.get(name).getAsString() : fallback;
  }

  @Override
  public synchronized void close() {
    closed = true;
    if (active != null) {
      finish(active, CLOSED_STATUS, "MAVLink connection closed");
    }
  }

  private static boolean samePeer(String expected, String actual) {
    if (expected == null || actual == null) {
      return Objects.equals(expected, actual);
    }
    return normalisePeer(expected).equals(normalisePeer(actual));
  }

  private static String normalisePeer(String address) {
    String value = address.trim();
    int portSeparator = value.lastIndexOf(':');
    if (portSeparator < 0) {
      return value.toLowerCase(Locale.ROOT);
    }
    String host = value.substring(0, portSeparator);
    int hostSeparator = host.lastIndexOf('/');
    if (hostSeparator >= 0 && hostSeparator < host.length() - 1) {
      host = host.substring(hostSeparator + 1);
    } else if (host.startsWith("/")) {
      host = host.substring(1);
    }
    if (host.startsWith("[") && host.endsWith("]")) {
      host = host.substring(1, host.length() - 1);
    }
    return host.toLowerCase(Locale.ROOT) + value.substring(portSeparator);
  }

  private static String fingerprint(JsonObject request, String destination) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HexFormat.of().formatHex(digest.digest((destination + "\n" + request).getBytes(StandardCharsets.UTF_8)));
    } catch (NoSuchAlgorithmException exception) {
      throw new IllegalStateException("SHA-256 digest is unavailable", exception);
    }
  }

}
