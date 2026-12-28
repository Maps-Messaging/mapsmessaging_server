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

import io.mapsmessaging.dto.rest.config.protocol.impl.MavlinkConfigDTO;
import java.util.Locale;
import java.util.Map;

record MavlinkMissionTransferPolicy(int ackTimeoutMillis, int countRetries, int finalAckRetries) {

  static MavlinkMissionTransferPolicy resolve(MavlinkConfigDTO config, MavlinkAutopilot autopilot) {
    synchronized (config) {
      Map<String, Integer> overrides = config.getMissionTransferPolicies().getOrDefault(autopilot.name().toLowerCase(Locale.ROOT), Map.of());
      // An ArduPilot that has committed the mission rejects the repeated final item.
      int finalRetries = autopilot == MavlinkAutopilot.ARDUPILOT ? 0 : config.getMissionFinalAckRetries();
      return new MavlinkMissionTransferPolicy(
          overrides.getOrDefault("missionAckTimeoutMillis", config.getMissionAckTimeoutMillis()),
          overrides.getOrDefault("missionCountRetries", config.getMissionCountRetries()),
          overrides.getOrDefault("missionFinalAckRetries", finalRetries));
    }
  }
}
