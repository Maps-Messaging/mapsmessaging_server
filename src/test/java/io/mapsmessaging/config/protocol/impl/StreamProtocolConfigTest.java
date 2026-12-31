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

import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class StreamProtocolConfigTest {

  @Test
  void schemaIsOptionalAndRoundTripsThroughConfiguration() {
    StreamProtocolConfig config = new StreamProtocolConfig(new ConfigurationProperties());
    assertEquals("", config.getSchemaName());
    assertEquals("", config.getEventQuery());
    assertEquals(-1L, config.getInitialDelay());
    assertEquals(0L, config.getTopicIdleTimeoutMillis());

    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("schemaName", "vessel-position");
    properties.put("eventQuery", ".vessels");
    properties.put("initialDelay", 15000L);
    properties.put("topic", "/ais/{mmsi}");
    properties.put("topicIdleTimeoutMillis", 900000L);
    config = new StreamProtocolConfig(properties);
    StreamProtocolConfig reloaded = new StreamProtocolConfig(config.toConfigurationProperties());
    assertEquals("vessel-position", reloaded.getSchemaName());
    assertEquals(".vessels", reloaded.getEventQuery());
    assertEquals(15000L, reloaded.getInitialDelay());
    assertEquals("/ais/{mmsi}", reloaded.getTopic());
    assertEquals(900000L, reloaded.getTopicIdleTimeoutMillis());
  }

  @Test
  void schemaReferenceParticipatesInUpdates() {
    StreamProtocolConfig config = new StreamProtocolConfig(new ConfigurationProperties());
    StreamProtocolConfigDTO updated = new StreamProtocolConfigDTO();
    updated.setSchemaName("vessel-position");
    updated.setEventQuery(".vessels");
    updated.setInitialDelay(0);
    updated.setTopicIdleTimeoutMillis(120000L);
    assertTrue(config.update(updated));
    assertEquals("vessel-position", config.getSchemaName());
    assertEquals(".vessels", config.getEventQuery());
    assertEquals(0L, config.getInitialDelay());
    assertEquals(120000L, config.getTopicIdleTimeoutMillis());
    assertTrue(config.update(new StreamProtocolConfigDTO()));
    assertEquals("", config.getSchemaName());
    assertEquals("", config.getEventQuery());
    assertEquals(-1L, config.getInitialDelay());
    assertEquals(0L, config.getTopicIdleTimeoutMillis());
  }

  @Test
  void negativeIdleTimeoutIsRejected() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("topicIdleTimeoutMillis", -1L);
    assertThrows(IllegalArgumentException.class, () -> new StreamProtocolConfig(properties));
    StreamProtocolConfig config = new StreamProtocolConfig(new ConfigurationProperties());
    StreamProtocolConfigDTO updated = new StreamProtocolConfigDTO();
    updated.setTopicIdleTimeoutMillis(-1L);
    assertThrows(IllegalArgumentException.class, () -> config.update(updated));
    assertEquals(0L, config.getTopicIdleTimeoutMillis());
  }
}
