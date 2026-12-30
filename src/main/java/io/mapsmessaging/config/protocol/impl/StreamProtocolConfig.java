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

package io.mapsmessaging.config.protocol.impl;

import io.mapsmessaging.config.Config;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamAssemblyType;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamEndianness;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;

import java.util.Locale;
import java.util.Objects;

public class StreamProtocolConfig extends StreamProtocolConfigDTO implements Config {

  public StreamProtocolConfig(ConfigurationProperties config) {
    ProtocolConfigFactory.unpack(config, this);
    topic = config.getProperty("topic", topic);
    assemblyType = StreamAssemblyType.valueOf(config.getProperty("assemblyType", assemblyType.name()).toUpperCase(Locale.ROOT));
    maxBufferSize = config.getIntProperty("maxBufferSize", maxBufferSize);
    lengthFieldSize = config.getIntProperty("lengthFieldSize", lengthFieldSize);
    endianness = StreamEndianness.valueOf(config.getProperty("endianness", endianness.name()).toUpperCase(Locale.ROOT));
    initialRequest = config.getProperty("initialRequest", initialRequest);
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if (!(config instanceof StreamProtocolConfigDTO updated)) {
      return false;
    }
    boolean changed = !Objects.equals(topic, updated.getTopic()) || assemblyType != updated.getAssemblyType()
        || maxBufferSize != updated.getMaxBufferSize() || lengthFieldSize != updated.getLengthFieldSize()
        || endianness != updated.getEndianness() || !Objects.equals(initialRequest, updated.getInitialRequest());
    topic = updated.getTopic();
    assemblyType = updated.getAssemblyType();
    maxBufferSize = updated.getMaxBufferSize();
    lengthFieldSize = updated.getLengthFieldSize();
    endianness = updated.getEndianness();
    initialRequest = updated.getInitialRequest();
    return ProtocolConfigFactory.update(this, updated) || changed;
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties properties = new ConfigurationProperties();
    ProtocolConfigFactory.pack(properties, this);
    properties.put("topic", topic);
    properties.put("assemblyType", assemblyType.name());
    properties.put("maxBufferSize", maxBufferSize);
    properties.put("lengthFieldSize", lengthFieldSize);
    properties.put("endianness", endianness.name());
    properties.put("initialRequest", initialRequest);
    return properties;
  }
}
