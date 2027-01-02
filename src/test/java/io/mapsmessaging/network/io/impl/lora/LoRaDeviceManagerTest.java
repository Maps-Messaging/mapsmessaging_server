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

package io.mapsmessaging.network.io.impl.lora;

import io.mapsmessaging.config.LoRaDeviceManagerConfig;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import io.mapsmessaging.network.LoRaEndPointURL;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class LoRaDeviceManagerTest {

  @Test
  void logical_endpoints_share_the_configured_physical_modem() {
    LoRaDeviceConfigDTO radio = new LoRaDeviceConfigDTO();
    radio.setName("radio");
    radio.setProvider(LoRaLinkProviderType.RAK_AT);
    radio.setMode(WorkMode.P2P);
    LoRaDeviceManagerConfig config = new LoRaDeviceManagerConfig();
    config.getDeviceConfigList().add(radio);
    LoRaDeviceManager manager = new LoRaDeviceManager(config);

    LoRaDevice device = manager.getDevice(new LoRaEndPointURL("lora://radio:2/"));
    assertNotNull(device);
    assertSame(radio, device.getConfig());
    assertSame(device, manager.getDevice(new LoRaEndPointURL("lora://radio:3/")));
    assertNull(manager.getDevice(new LoRaEndPointURL("lora://unknown:2/")));
  }
}
