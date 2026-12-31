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

package io.mapsmessaging.dto.rest.config.protocol.impl;

import io.mapsmessaging.BuildInfo;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(doNotUseGetters = true)
@Schema(description = "Identity announced on each outbound CoT connection before application events and periodically refreshed")
public class CotGatewayIdentityDTO {

  @Schema(description = "Enable gateway identification on outbound connections", defaultValue = "true")
  private boolean enabled = true;

  @Schema(description = "Gateway refresh interval in milliseconds; zero announces only on connection", defaultValue = "10000", minimum = "0", maximum = "29999")
  private int announcementIntervalMillis = 10_000;

  @Schema(description = "Unique gateway CoT UID", defaultValue = "MAPS-TAK-GATEWAY")
  private String uid = "MAPS-TAK-GATEWAY";

  @Schema(description = "Gateway callsign", defaultValue = "MAPS-TAK")
  private String callsign = "MAPS-TAK";

  @Schema(description = "Gateway device description", example = "Gateway")
  private String device = "Gateway";

  @Schema(description = "Gateway platform", example = "MapsMessaging")
  private String platform = "MapsMessaging";

  @Schema(description = "Gateway operating environment", example = "Java")
  private String os = "Java";

  @Schema(description = "Gateway version override; defaults to the current server build version")
  private String version;

  public String getVersion() {
    return version == null ? BuildInfo.getBuildVersion() : version;
  }

  /** Keep the runtime build default out of persisted YAML unless an override was configured. */
  public String configuredVersion() {
    return version;
  }

  public void validate() {
    if (announcementIntervalMillis < 0 || announcementIntervalMillis >= 30_000) {
      throw new IllegalArgumentException("CoT gatewayIdentity announcementIntervalMillis must be zero or less than the 30000 ms stale period");
    }
    if (enabled && (missing(uid) || missing(callsign) || missing(device) || missing(platform) || missing(os) || missing(getVersion()))) {
      throw new IllegalArgumentException("CoT gatewayIdentity requires uid, callsign, device, platform, os and version");
    }
  }

  private static boolean missing(String value) {
    return value == null || value.isBlank();
  }
}
