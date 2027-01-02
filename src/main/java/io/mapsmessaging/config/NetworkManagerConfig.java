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

import io.mapsmessaging.config.network.EndPointServerConfig;
import io.mapsmessaging.config.network.impl.LoRaEndPointConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.NetworkManagerConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.license.FeatureManager;
import io.mapsmessaging.network.LoRaEndPointURL;
import io.mapsmessaging.utilities.configuration.ConfigurationManager;
import lombok.NoArgsConstructor;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

@NoArgsConstructor
public class NetworkManagerConfig extends NetworkManagerConfigDTO implements Config, ConfigManager {

  private transient Consumer<EndPointServerConfigDTO> onLoRaUpdate;

  public void onLoRaUpdate(Consumer<EndPointServerConfigDTO> listener) {
    onLoRaUpdate = listener;
  }

  private void notifyLoRa(EndPointServerConfigDTO changed) {
    if (onLoRaUpdate != null && changed.getEndPointConfig() instanceof LoRaEndPointConfigDTO) {
      onLoRaUpdate.accept(changed);
    }
  }

  NetworkManagerConfig(ConfigurationProperties config) {
    this.preferIpV6Addresses = config.getBooleanProperty("preferIPv6Addresses", preferIpV6Addresses);
    this.scanNetworkChanges = config.getBooleanProperty("scanNetworkChanges", scanNetworkChanges);
    this.scanInterval = config.getIntProperty("scanInterval", scanInterval);

    this.endPointServerConfigList = new ArrayList<>();
    Object obj = config.get("data");
    if (obj instanceof List) {
      for (ConfigurationProperties entry : (List<ConfigurationProperties>) obj) {
        this.endPointServerConfigList.add(new EndPointServerConfig(entry));
      }
    } else if (obj instanceof ConfigurationProperties configurationProperties) {
      this.endPointServerConfigList.add(new EndPointServerConfig(configurationProperties));
    }
    validateLoRaBindings(endPointServerConfigList);
  }

  private record LoRaBinding(String device, int networkId, int address) {
  }

  private static void validateLoRaBindings(List<EndPointServerConfigDTO> endpoints) {
    Set<LoRaBinding> bindings = new HashSet<>();
    for (EndPointServerConfigDTO endpoint : endpoints) {
      if (endpoint.getEndPointConfig() instanceof LoRaEndPointConfigDTO config) {
        LoRaEndPointURL url = LoRaEndPointConfig.validateAddress(endpoint.getUrl());
        LoRaBinding binding = new LoRaBinding(url.getHost(), config.getNetworkId(), url.getPort());
        if (!bindings.add(binding)) {
          throw new IllegalArgumentException("Duplicate LoRa endpoint " + binding);
        }
      }
    }
  }

  public static NetworkManagerConfig getInstance() {
    return  ConfigurationManager.getInstance().getConfiguration(NetworkManagerConfig.class);
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if(config instanceof EndPointServerConfigDTO dto)  {
      return updateEndPointServerConfig(dto);
    }

    if (!(config instanceof NetworkManagerConfigDTO newConfig)) {
      return false;
    }
    validateLoRaBindings(newConfig.getEndPointServerConfigList());
    boolean hasChanged = false;
    if (this.preferIpV6Addresses != newConfig.isPreferIpV6Addresses()) {
      this.preferIpV6Addresses = newConfig.isPreferIpV6Addresses();
      hasChanged = true;
    }
    if (this.scanNetworkChanges != newConfig.isScanNetworkChanges()) {
      this.scanNetworkChanges = newConfig.isScanNetworkChanges();
      hasChanged = true;
    }
    if (this.scanInterval != newConfig.getScanInterval()) {
      this.scanInterval = newConfig.getScanInterval();
      hasChanged = true;
    }
    if (this.endPointServerConfigList.size() != newConfig.getEndPointServerConfigList().size()) {
      this.endPointServerConfigList = newConfig.getEndPointServerConfigList();
      hasChanged = true;
    } else {
      for (int i = 0; i < this.endPointServerConfigList.size(); i++) {
        if (!this.endPointServerConfigList.get(i).equals(newConfig.getEndPointServerConfigList().get(i))) {
          this.endPointServerConfigList.set(i, newConfig.getEndPointServerConfigList().get(i));
          hasChanged = true;
        }
      }
    }

    if (hasChanged && onLoRaUpdate != null) {
      endPointServerConfigList.forEach(this::notifyLoRa);
    }
    return hasChanged;
  }

  private boolean updateEndPointServerConfig(EndPointServerConfigDTO endPointServerConfig) {
    for(EndPointServerConfigDTO endPointServerConfigDTO : this.endPointServerConfigList) {
      String name = endPointServerConfigDTO.getName();
      if(name == null) {
        name = endPointServerConfigDTO.getUrl();
      }
      if(name.equals(endPointServerConfig.getName())
          && endPointServerConfigDTO instanceof EndPointServerConfig matchedEndPointServerConfig) {
        if (endPointServerConfig.getEndPointConfig() instanceof LoRaEndPointConfigDTO next) {
          EndPointServerConfigDTO candidate = new EndPointServerConfigDTO();
          candidate.setUrl(matchedEndPointServerConfig.getUrl());
          candidate.setEndPointConfig(next);
          validateLoRaBindings(endPointServerConfigList.stream().map(entry -> entry == matchedEndPointServerConfig ? candidate : entry).toList());
        }
        boolean changed = matchedEndPointServerConfig.update(endPointServerConfig);
        if (changed) {
          notifyLoRa(matchedEndPointServerConfig);
        }
        return changed;
      }
    }
    return false;
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties config = new ConfigurationProperties();
    List<Map<String, Object>> data = new ArrayList<>();
    for (EndPointServerConfigDTO endPointServerConfig : this.endPointServerConfigList) {
      ConfigurationProperties endPoint = ((Config)endPointServerConfig).toConfigurationProperties();
      data.add(endPoint.getMap());
    }

    config.put("data", data);
    config.put("preferIPv6Addresses", this.preferIpV6Addresses);
    config.put("scanInterval", this.scanInterval);
    config.put("scanNetworkChanges", this.scanNetworkChanges);

    return config;
  }

  @Override
  public ConfigManager load(FeatureManager featureManager) {
    return new NetworkManagerConfig(ConfigurationManager.getInstance().getProperties(getName()));
  }

  @Override
  public void save() throws IOException {
    ConfigurationManager.getInstance().saveConfiguration(getName(), toConfigurationProperties());
  }


  @Override
  public String getName() {
    return "NetworkManager";
  }
}
