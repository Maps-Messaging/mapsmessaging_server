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

package io.mapsmessaging.config.network.impl;

import io.mapsmessaging.config.Config;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.network.LoRaEndPointURL;
import java.util.Locale;

public class LoRaEndPointConfig extends LoRaEndPointConfigDTO implements Config {

  public LoRaEndPointConfig(String url, ConfigurationProperties properties) {
    validateAddress(url);
    NetworkConfigFactory.unpack(properties, this);
    String networkId = properties.getProperty("networkId", "").trim();
    if (networkId.startsWith("0x") || networkId.startsWith("0X")) {
      setNetworkId(Integer.parseInt(networkId.substring(2), 16));
    } else {
      setNetworkId(properties.get("networkId") == null ? DEFAULT_NETWORK_ID : properties.getIntProperty("networkId", -1));
    }
    setFPort(properties.get("fPort") == null ? 1 : properties.getIntProperty("fPort", 0));
    setConfirmed(properties.getBooleanProperty("confirmed", false));
  }

  public static LoRaEndPointURL validateAddress(String url) {
    LoRaEndPointURL endpoint = new LoRaEndPointURL(url);
    if (endpoint.getHost().isBlank() || endpoint.getPort() < 1 || endpoint.getPort() > 254) {
      throw new IllegalArgumentException("LoRa endpoint requires a device name and local node address in [1,254]");
    }
    return endpoint;
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if (!(config instanceof LoRaEndPointConfigDTO next)) {
      return false;
    }
    boolean changed = NetworkConfigFactory.update(this, next);
    if (getNetworkId() != next.getNetworkId() || getFPort() != next.getFPort() || isConfirmed() != next.isConfirmed()) {
      setNetworkId(next.getNetworkId());
      setFPort(next.getFPort());
      setConfirmed(next.isConfirmed());
      changed = true;
    }
    return changed;
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties properties = new ConfigurationProperties();
    NetworkConfigFactory.pack(properties, this);
    properties.put("connectionTimeout", getConnectionTimeout());
    properties.put("networkId", String.format(Locale.ROOT, "0x%04X", getNetworkId()));
    properties.put("fPort", getFPort());
    properties.put("confirmed", isConfirmed());
    return properties;
  }
}
