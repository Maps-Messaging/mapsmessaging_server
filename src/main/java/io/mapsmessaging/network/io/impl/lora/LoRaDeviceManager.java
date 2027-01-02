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
import io.mapsmessaging.network.EndPointURL;

import java.util.ArrayList;
import java.util.List;

@SuppressWarnings("java:S6548") // yes it is a singleton
public class LoRaDeviceManager {

  private static class Holder {
    static final LoRaDeviceManager INSTANCE = new LoRaDeviceManager(LoRaDeviceManagerConfig.getInstance());
  }
  public static LoRaDeviceManager getInstance() {
    return Holder.INSTANCE;
  }

  private final List<LoRaDevice> physicalDevices;

  LoRaDeviceManager(LoRaDeviceManagerConfig config) {
    physicalDevices = config.getDeviceConfigList().stream().map(LoRaDevice::new).toList();
    // The device inventory belongs to startup. Only refresh existing names.
    config.onDeviceUpdate(devices -> {
      for (LoRaDevice device : physicalDevices) {
        devices.stream().filter(next -> next.getName().equals(device.getName())).findFirst().ifPresent(device::reconfigure);
      }
    });
  }

  public List<LoRaDevice> getDevices() {
    return new ArrayList<>(physicalDevices);
  }

  public LoRaDevice getDevice(EndPointURL url) {
    return physicalDevices.stream().filter(device -> device.getName().equals(url.getHost())).findFirst().orElse(null);
  }
}
