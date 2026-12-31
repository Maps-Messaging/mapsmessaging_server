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
import io.mapsmessaging.config.ConfigHelper;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamAssemblyType;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamEndianness;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Objects;

public class StreamProtocolConfig extends StreamProtocolConfigDTO implements Config {

  public StreamProtocolConfig(ConfigurationProperties config) {
    ProtocolConfigFactory.unpack(config, this);
    topic = config.getProperty("topic", topic);
    schemaName = config.getProperty("schemaName", schemaName);
    eventQuery = config.getProperty("eventQuery", eventQuery);
    assemblyType = StreamAssemblyType.valueOf(config.getProperty("assemblyType", assemblyType.name()).toUpperCase(Locale.ROOT));
    maxBufferSize = config.getIntProperty("maxBufferSize", maxBufferSize);
    lengthFieldSize = config.getIntProperty("lengthFieldSize", lengthFieldSize);
    endianness = StreamEndianness.valueOf(config.getProperty("endianness", endianness.name()).toUpperCase(Locale.ROOT));
    initialRequest = config.getProperty("initialRequest", initialRequest);
    httpMethod = config.getProperty("httpMethod", httpMethod);
    httpBody = config.getProperty("httpBody", httpBody);
    pollInterval = config.getLongProperty("pollInterval", pollInterval);
    topicIdleTimeoutMillis = validateIdleTimeout(config.getLongProperty("topicIdleTimeoutMillis", topicIdleTimeoutMillis));
    initialDelay = config.getLongProperty("initialDelay", initialDelay);
    responseTimeout = config.getLongProperty("responseTimeout", responseTimeout);
    webSocketSubprotocol = config.getProperty("webSocketSubprotocol", webSocketSubprotocol);
    Object headers = config.get("httpHeaders");
    if (headers instanceof ConfigurationProperties headerProperties) {
      ConfigHelper.buildMap(headerProperties).forEach((name, value) -> httpHeaders.put(name, Objects.toString(value, "")));
    } else if (headers != null) {
      throw new IllegalArgumentException("httpHeaders must be a map");
    }
  }

  private static long validateIdleTimeout(long timeout) {
    if (timeout < 0) {
      throw new IllegalArgumentException("topicIdleTimeoutMillis must be nonnegative");
    }
    return timeout;
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if (!(config instanceof StreamProtocolConfigDTO updated)) {
      return false;
    }
    long idleTimeout = validateIdleTimeout(updated.getTopicIdleTimeoutMillis());
    boolean changed = topicIdleTimeoutMillis != idleTimeout || !Objects.equals(topic, updated.getTopic()) || !Objects.equals(schemaName, updated.getSchemaName())
        || !Objects.equals(eventQuery, updated.getEventQuery()) || assemblyType != updated.getAssemblyType()
        || maxBufferSize != updated.getMaxBufferSize() || lengthFieldSize != updated.getLengthFieldSize()
        || endianness != updated.getEndianness() || !Objects.equals(initialRequest, updated.getInitialRequest())
        || !Objects.equals(httpMethod, updated.getHttpMethod()) || !Objects.equals(httpHeaders, updated.getHttpHeaders())
        || !Objects.equals(httpBody, updated.getHttpBody()) || pollInterval != updated.getPollInterval() || initialDelay != updated.getInitialDelay()
        || responseTimeout != updated.getResponseTimeout() || !Objects.equals(webSocketSubprotocol, updated.getWebSocketSubprotocol());
    topic = updated.getTopic();
    schemaName = updated.getSchemaName();
    eventQuery = updated.getEventQuery();
    assemblyType = updated.getAssemblyType();
    maxBufferSize = updated.getMaxBufferSize();
    lengthFieldSize = updated.getLengthFieldSize();
    endianness = updated.getEndianness();
    initialRequest = updated.getInitialRequest();
    httpMethod = updated.getHttpMethod();
    httpHeaders = updated.getHttpHeaders() == null ? new LinkedHashMap<>() : new LinkedHashMap<>(updated.getHttpHeaders());
    httpBody = updated.getHttpBody();
    pollInterval = updated.getPollInterval();
    topicIdleTimeoutMillis = idleTimeout;
    initialDelay = updated.getInitialDelay();
    responseTimeout = updated.getResponseTimeout();
    webSocketSubprotocol = updated.getWebSocketSubprotocol();
    return ProtocolConfigFactory.update(this, updated) || changed;
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties properties = new ConfigurationProperties();
    ProtocolConfigFactory.pack(properties, this);
    properties.put("topic", topic);
    properties.put("schemaName", schemaName);
    properties.put("eventQuery", eventQuery);
    properties.put("assemblyType", assemblyType.name());
    properties.put("maxBufferSize", maxBufferSize);
    properties.put("lengthFieldSize", lengthFieldSize);
    properties.put("endianness", endianness.name());
    properties.put("initialRequest", initialRequest);
    properties.put("httpMethod", httpMethod);
    properties.put("httpHeaders", new ConfigurationProperties(new LinkedHashMap<String, Object>(httpHeaders)));
    properties.put("httpBody", httpBody);
    properties.put("pollInterval", pollInterval);
    properties.put("topicIdleTimeoutMillis", topicIdleTimeoutMillis);
    properties.put("initialDelay", initialDelay);
    properties.put("responseTimeout", responseTimeout);
    properties.put("webSocketSubprotocol", webSocketSubprotocol);
    return properties;
  }
}
