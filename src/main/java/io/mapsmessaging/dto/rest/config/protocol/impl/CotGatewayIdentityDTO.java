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

import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;

@Data
@Schema(description = "Identity announced once on each outbound CoT connection before application events")
public class CotGatewayIdentityDTO {

  @Schema(description = "Unique gateway CoT UID", example = "MAPS-SYD-GATEWAY")
  private String uid;

  @Schema(description = "Gateway callsign", example = "MAPS-SYD")
  private String callsign;

  @Schema(description = "Gateway device description", example = "Gateway")
  private String device;

  @Schema(description = "Gateway platform", example = "MapsMessaging")
  private String platform;

  @Schema(description = "Gateway operating environment", example = "Java")
  private String os;

  @Schema(description = "Gateway version", example = "4.6.0")
  private String version;

  public void validate() {
    if (missing(uid) || missing(callsign) || missing(device) || missing(platform) || missing(os) || missing(version)) {
      throw new IllegalArgumentException("CoT gatewayIdentity requires uid, callsign, device, platform, os and version");
    }
  }

  private static boolean missing(String value) {
    return value == null || value.isBlank();
  }
}
