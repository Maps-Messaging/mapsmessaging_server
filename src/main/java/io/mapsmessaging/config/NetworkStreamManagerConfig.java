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

import io.mapsmessaging.config.network.EndPointConnectionServerConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.NetworkStreamManagerConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointConnectionServerConfigDTO;
import io.mapsmessaging.license.FeatureManager;
import io.mapsmessaging.network.StreamSourceAddress;
import io.mapsmessaging.utilities.configuration.ConfigurationManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

public class NetworkStreamManagerConfig extends NetworkStreamManagerConfigDTO implements Config, ConfigManager {

  public NetworkStreamManagerConfig() {
  }

  public NetworkStreamManagerConfig(ConfigurationProperties properties) {
    setSchemaLoadingVersion(properties.getIntProperty("schemaLoadingVersion", getSchemaLoadingVersion()));
    Object sources = properties.get("data");
    if (sources instanceof List<?> entries) {
      for (Object entry : entries) {
        if (!(entry instanceof ConfigurationProperties config)) {
          throw new IllegalArgumentException("Stream source must be a configuration object");
        }
        data.add(loadSource(config));
      }
    } else if (sources instanceof ConfigurationProperties config) {
      data.add(loadSource(config));
    } else if (sources != null) {
      throw new IllegalArgumentException("NetworkStreamManager.data must be a list of stream sources");
    }
  }

  private static EndPointConnectionServerConfig loadSource(ConfigurationProperties config) {
    return new EndPointConnectionServerConfig(config, StreamSourceAddress.transportUrl(config.getProperty("url")));
  }

  public static NetworkStreamManagerConfig getInstance() {
    return ConfigurationManager.getInstance().getConfiguration(NetworkStreamManagerConfig.class);
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if (!(config instanceof NetworkStreamManagerConfigDTO updated)) {
      return false;
    }
    if (data.equals(updated.getData())) {
      return false;
    }
    // Live configuration changes require endpoint lifecycle coordination and are not supported yet.
    throw new UnsupportedOperationException("Stream sources are configured in NetworkStreamManager.yaml; restart to apply changes");
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties properties = new ConfigurationProperties();
    List<ConfigurationProperties> entries = new ArrayList<>();
    for (EndPointConnectionServerConfigDTO entry : data) {
      entries.add(((EndPointConnectionServerConfig) entry).toConfigurationProperties());
    }
    properties.put("type", getType());
    properties.put("schemaLoadingVersion", getSchemaLoadingVersion());
    properties.put("data", entries);
    return properties;
  }

  @Override
  public ConfigManager load(FeatureManager featureManager) {
    return new NetworkStreamManagerConfig(ConfigurationManager.getInstance().getProperties(getName()));
  }

  @Override
  public void save() throws IOException {
    ConfigurationManager.getInstance().saveConfiguration(getName(), toConfigurationProperties());
  }

  @Override
  public String getName() {
    return "NetworkStreamManager";
  }
}
