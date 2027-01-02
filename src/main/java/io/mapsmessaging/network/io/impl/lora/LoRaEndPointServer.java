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
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.network.EndPointURL;
import io.mapsmessaging.network.io.EndPointServer;
import io.mapsmessaging.network.io.Selectable;
import io.mapsmessaging.network.io.impl.Selector;
import io.mapsmessaging.network.protocol.ProtocolImplFactory;

import java.io.IOException;
import java.util.List;

public final class LoRaEndPointServer extends EndPointServer {
  private final LoRaDevice device;
  private final ProtocolImplFactory protocol;
  private final List<String> parent;
  private LoRaEndPoint endpoint;
  private final int networkId;
  private int fPort;
  private boolean confirmed;

  LoRaEndPointServer(EndPointURL url, EndPointServerConfigDTO config, LoRaDevice device, ProtocolImplFactory protocol, List<String> parent) {
    super(null, url, config);
    this.device = device;
    this.protocol = protocol;
    this.parent = parent;
    LoRaEndPointConfigDTO settings = (LoRaEndPointConfigDTO) config.getEndPointConfig();
    networkId = settings.getNetworkId();
    fPort = settings.getFPort();
    confirmed = settings.isConfirmed();
  }

  public synchronized void reconfigure(EndPointServerConfigDTO changed) {
    if (!getConfig().getUrl().equals(changed.getUrl()) || !(changed.getEndPointConfig() instanceof LoRaEndPointConfigDTO settings)
        || settings.getNetworkId() != networkId) {
      return;
    }
    fPort = settings.getFPort();
    confirmed = settings.isConfirmed();
    if (endpoint != null) {
      endpoint.configureDelivery(fPort, confirmed);
    }
  }

  @Override
  public synchronized void start() throws IOException {
    if (endpoint != null) {
      return;
    }
    LoRaEndPoint next = new LoRaEndPoint(generateID(), this, device, parent, networkId);
    next.configureDelivery(fPort, confirmed);
    try {
      // No IP broadcast address. MQTT-SN's UDP advertiser must not run on a modem.
      protocol.create(next, new LoRaInterfaceInformation(LoRaPacket.MTU, null));
      endpoint = next;
    } catch (IOException | RuntimeException failure) {
      try {
        next.close();
      } catch (IOException cleanup) {
        failure.addSuppressed(cleanup);
      }
      throw failure;
    }
  }

  @Override
  public synchronized void register() {
    if (endpoint != null) {
      device.attach(endpoint);
    }
  }

  @Override
  public synchronized void deregister() {
    if (endpoint != null) {
      device.detach(endpoint);
    }
  }

  @Override
  public synchronized void close() throws IOException {
    LoRaEndPoint current = endpoint;
    endpoint = null;
    try {
      if (current != null) {
        try {
          current.close();
        } finally {
          protocol.closed(current);
        }
      }
    } finally {
      super.close();
    }
  }

  @Override
  public void selected(Selectable selectable, Selector selector, int selection) {
    // Serial receive callbacks signal the logical endpoint directly.
  }

  @Override
  protected Logger createLogger(String url) {
    return LoggerFactory.getLogger(LoRaEndPointServer.class);
  }
}
