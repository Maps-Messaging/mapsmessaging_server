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

package io.mapsmessaging.dto.rest.config.network.impl;

import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.EXISTING_PROPERTY, property = "type")
@EqualsAndHashCode(callSuper = true)
@Schema(description = "Logical LoRa datagram endpoint. The URL port is the local node address (1–254).")
public class LoRaEndPointConfigDTO extends UdpConfigDTO {

  public static final int DEFAULT_NETWORK_ID = 0x4D50;

  @Schema(description = "Unsigned MAPS network ID, default 0x4D50", minimum = "0", maximum = "65535", defaultValue = "19792")
  private int networkId = DEFAULT_NETWORK_ID;

  @Schema(description = "LoRaWAN application port", minimum = "1", maximum = "223", defaultValue = "1")
  private int fPort = 1;

  @Schema(description = "Request confirmed LoRaWAN uplinks", defaultValue = "false")
  private boolean confirmed;

  public LoRaEndPointConfigDTO() {
    super("lora");
  }

  public void setNetworkId(int networkId) {
    if (networkId < 0 || networkId > 0xffff) {
      throw new IllegalArgumentException("LoRa networkId must be in [0,65535]");
    }
    this.networkId = networkId;
  }

  @JsonProperty("fPort")
  public int getFPort() {
    return fPort;
  }

  @JsonProperty("fPort")
  public void setFPort(int fPort) {
    if (fPort < 1 || fPort > 223) {
      throw new IllegalArgumentException("LoRaWAN fPort must be in [1,223]");
    }
    this.fPort = fPort;
  }
}
