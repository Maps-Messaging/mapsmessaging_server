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

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.util.Map;

/** A read-back uses the same target and retry policy for the entire transfer. */
final class MavlinkMissionDownload {

  static final int REQUEST_LIST = 43;
  final int expected;
  private final JsonObject list;
  int next = -1;
  int retries;

  MavlinkMissionDownload(MavlinkTransaction transaction, JsonElement count) {
    if (transaction.messages.size() != 1 || transaction.missionType != 0 || transaction.component == 0
        || !count.isJsonPrimitive() || !count.getAsJsonPrimitive().isNumber()) {
      throw new IllegalArgumentException("Expected a targeted mission list request and item count");
    }
    expected = count.getAsBigDecimal().intValueExact();
    if (expected < 1 || expected > 65535) {
      throw new IllegalArgumentException("Invalid expected mission item count");
    }
    list = transaction.messages.getFirst();
  }

  boolean waitingForCount() {
    return next < 0;
  }

  void start() {
    next = 0;
  }

  JsonObject request() {
    if (waitingForCount()) {
      return list;
    }
    JsonObject request = packet(MavlinkMessageIds.MISSION_REQUEST_INT);
    request.getAsJsonObject("payload").addProperty("seq", next);
    return request;
  }

  JsonObject ack(boolean complete) {
    JsonObject ack = packet(MavlinkMessageIds.MISSION_ACK);
    ack.getAsJsonObject("payload").addProperty("type", complete ? 0 : 15);
    return ack;
  }

  private JsonObject packet(int id) {
    JsonObject packet = list.deepCopy();
    packet.getAsJsonObject("header").addProperty("messageId", id);
    return packet;
  }

  // The audit serializer otherwise drops non-finite values. An unspecified yaw is distinct from a missing field.
  void preserveNaN(Map<String, Object> fields, JsonObject payload) {
    if (fields.get("param4") instanceof Number yaw && Double.isNaN(yaw.doubleValue())) {
      payload.addProperty("param4", "NaN");
    }
  }
}
