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

package io.mapsmessaging.config;

import io.mapsmessaging.dto.rest.config.lora.LoRaAbpConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaOtaaConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaP2PConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaWanConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.lora.api.AbpCredentials;
import io.mapsmessaging.lora.api.JoinMode;
import io.mapsmessaging.lora.api.LoRaWanConfig;
import io.mapsmessaging.lora.api.OtaaCredentials;
import io.mapsmessaging.lora.api.P2PConfig;
import io.mapsmessaging.lora.dto.LoRaLinkCreateRequest;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import io.mapsmessaging.lora.dto.RakAtProviderConfig;
import io.mapsmessaging.lora.dto.SerialTransportConfig;

/** Maps physical settings to library requests without opening a port or activating the modem. */
public final class LoRaModemConfig {

  private LoRaModemConfig() {
  }

  public static LoRaLinkCreateRequest linkRequest(LoRaDeviceConfigDTO device) {
    SerialDeviceDTO serial = device.getSerialDevice();
    SerialTransportConfig transport = SerialTransportConfig.builder()
        .portName(serial.getPort()).baudRate(serial.getBaudRate()).readTimeoutMillis(serial.getReadTimeOut())
        .echoSuppression(device.isEchoSuppression()).build();
    return LoRaLinkCreateRequest.builder()
        .providerType(device.getProvider()).initialWorkMode(device.getMode()).serialTransportConfig(transport)
        .rakAtProviderConfig(device.getProvider() == LoRaLinkProviderType.RAK_AT ? RakAtProviderConfig.builder().build() : null)
        .build();
  }

  public static P2PConfig p2p(LoRaP2PConfigDTO radio) {
    return P2PConfig.builder()
        .frequencyHz(radio.frequencyHz()).spreadingFactor(radio.spreadingFactor()).bandwidthIndex(radio.bandwidthIndex())
        .codingRate(radio.codingRate()).preambleLength(radio.preambleLength()).transmitPowerDbm(radio.transmitPowerDbm()).build();
  }

  public static LoRaWanConfig loRaWan(LoRaWanConfigDTO radio) {
    LoRaWanConfig.LoRaWanConfigBuilder config = LoRaWanConfig.builder()
        .bandId(radio.bandId()).channelMask(radio.channelMask()).deviceClass(radio.deviceClass())
        .adaptiveDataRate(radio.adaptiveDataRate()).dataRate(radio.dataRate()).joinMode(radio.joinMode());
    if (radio.joinMode() == JoinMode.OTAA) {
      LoRaOtaaConfigDTO otaa = radio.otaa();
      config.otaaCredentials(OtaaCredentials.builder().deviceEui(otaa.deviceEui()).applicationEui(otaa.applicationEui()).applicationKey(otaa.applicationKey()).build());
    } else {
      LoRaAbpConfigDTO abp = radio.abp();
      config.abpCredentials(AbpCredentials.builder().deviceAddress(abp.deviceAddress()).networkSessionKey(abp.networkSessionKey())
          .applicationSessionKey(abp.applicationSessionKey()).build());
    }
    return config.build();
  }
}
