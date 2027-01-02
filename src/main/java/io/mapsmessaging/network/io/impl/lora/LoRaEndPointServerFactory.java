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

import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.network.EndPointURL;
import io.mapsmessaging.network.admin.EndPointManagerJMX;
import io.mapsmessaging.network.io.AcceptHandler;
import io.mapsmessaging.network.io.EndPointServer;
import io.mapsmessaging.network.io.EndPointServerFactory;
import io.mapsmessaging.network.io.impl.SelectorLoadManager;
import io.mapsmessaging.network.protocol.ProtocolFactory;
import io.mapsmessaging.network.protocol.ProtocolImplFactory;

import java.io.IOException;
import java.util.List;

public class LoRaEndPointServerFactory implements EndPointServerFactory {
  @Override
  public EndPointServer instance(EndPointURL url, SelectorLoadManager selector, AcceptHandler acceptHandler, EndPointServerConfigDTO config,
                                 EndPointManagerJMX manager) throws IOException {
    LoRaDevice device = LoRaDeviceManager.getInstance().getDevice(url);
    if (device == null) {
      throw new IOException("Unknown LoRa device " + url.getHost());
    }
    ProtocolImplFactory protocol = new ProtocolFactory(config.getProtocols()).getBoundedProtocol();
    if (protocol == null || !"udp".equalsIgnoreCase(protocol.getTransportType())) {
      throw new IOException("LoRa requires a single datagram protocol");
    }
    return new LoRaEndPointServer(url, config, device, protocol, manager == null ? List.of() : manager.getTypePath());
  }

  @Override
  public String getName() {
    return "lora";
  }

  @Override
  public String getDescription() {
    return "LoRa serial modem datagram server";
  }

  @Override
  public boolean active() {
    return true;
  }
}
