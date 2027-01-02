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

package io.mapsmessaging.dto.rest.config.lora;

import com.fasterxml.jackson.annotation.JsonProperty;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.lora.api.JoinMode;
import io.mapsmessaging.lora.api.LoRaWanClass;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.ToString;

@Data
@EqualsAndHashCode(callSuper = true)
@Schema(description = "Physical LoRa modem. Select the settings matching the work mode.")
public class LoRaDeviceConfigDTO extends BaseConfigDTO {

  @Schema(description = "Unique name referenced by the LoRa endpoint URL", example = "loraRadio0", requiredMode = Schema.RequiredMode.REQUIRED)
  private String name;
  @Schema(description = "Serial modem provider", example = "RAK_AT", requiredMode = Schema.RequiredMode.REQUIRED)
  private LoRaLinkProviderType provider;
  @Schema(description = "Physical radio work mode", example = "P2P", requiredMode = Schema.RequiredMode.REQUIRED)
  private WorkMode mode;
  @Schema(description = "Serial connection selected by serial number or port", requiredMode = Schema.RequiredMode.REQUIRED)
  private SerialDeviceDTO serialDevice;
  @Schema(description = "Suppress modem echoes of transmitted commands", example = "true", defaultValue = "false")
  private boolean echoSuppression;
  @Schema(description = "Radio parameters for P2P mode")
  private P2P p2p;
  @ToString.Exclude
  @Schema(description = "LoRaWAN provisioning and activation settings")
  private LoRaWan lorawan;

  @Schema(name = "LoRaP2PSettings")
  public record P2P(long frequencyHz, int spreadingFactor, int bandwidthIndex, int codingRate, int preambleLength, int transmitPowerDbm) {
  }

  @Schema(name = "LoRaWanSettings")
  public record LoRaWan(int bandId, String channelMask, LoRaWanClass deviceClass, boolean adaptiveDataRate, int dataRate,
                        JoinMode joinMode, boolean joinOnStartup, Otaa otaa, Abp abp) {
  }

  @Schema(name = "LoRaOtaaSettings")
  public record Otaa(String deviceEui, String applicationEui, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String applicationKey) {
    @Override
    public String toString() {
      return "OTAA";
    }
  }

  @Schema(name = "LoRaAbpSettings")
  public record Abp(String deviceAddress, @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String networkSessionKey,
                    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY) String applicationSessionKey) {
    @Override
    public String toString() {
      return "ABP";
    }
  }
}
