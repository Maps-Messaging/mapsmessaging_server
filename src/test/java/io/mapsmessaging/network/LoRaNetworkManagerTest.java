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

package io.mapsmessaging.network;

import io.mapsmessaging.MessageDaemon;
import io.mapsmessaging.config.NetworkManagerConfig;
import io.mapsmessaging.config.network.EndPointServerConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.license.FeatureManager;
import io.mapsmessaging.network.admin.EndPointManagerJMX;
import io.mapsmessaging.network.admin.NetworkManagerJMX;
import io.mapsmessaging.network.io.EndPointServer;
import io.mapsmessaging.network.io.impl.lora.LoRaEndPointServerFactory;
import org.junit.jupiter.api.Test;
import org.mockito.MockedConstruction;
import org.mockito.MockedStatic;

import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.Mockito.*;

class LoRaNetworkManagerTest {

  @Test
  void same_radio_and_node_on_different_networks_start_and_stop_independently() throws Exception {
    NetworkManagerConfig config = new NetworkManagerConfig();
    config.setEndPointServerConfigList(List.of(listener("sensors", "0x4D50"), listener("weather", "0x4D51")));
    FeatureManager features = mock(FeatureManager.class);
    when(features.isEnabled("network.lora")).thenReturn(true);
    MessageDaemon daemon = mock(MessageDaemon.class);
    when(daemon.getUuid()).thenReturn(UUID.randomUUID());
    EndPointServer sensors = mock(EndPointServer.class);
    EndPointServer weather = mock(EndPointServer.class);
    String previous = System.getProperty("java.net.preferIPv6Addresses");
    try (MockedStatic<NetworkManagerConfig> settings = mockStatic(NetworkManagerConfig.class);
         MockedStatic<MessageDaemon> runtime = mockStatic(MessageDaemon.class);
         MockedConstruction<NetworkManagerJMX> networkJmx = mockConstruction(NetworkManagerJMX.class);
         MockedConstruction<EndPointManagerJMX> endpointJmx = mockConstruction(EndPointManagerJMX.class);
         MockedConstruction<LoRaEndPointServerFactory> radios = mockConstruction(LoRaEndPointServerFactory.class, (factory, context) -> {
           when(factory.getName()).thenReturn("lora");
           when(factory.active()).thenReturn(true);
           when(factory.instance(any(), isNull(), any(), any(), any())).thenReturn(sensors, weather);
         })) {
      settings.when(NetworkManagerConfig::getInstance).thenReturn(config);
      runtime.when(MessageDaemon::getInstance).thenReturn(daemon);
      NetworkManager manager = new NetworkManager(features);
      try {
        manager.initialise();
        assertEquals(2, manager.size());
        List<EndPointManager> listeners = manager.getAll();
        assertNotEquals(listeners.getFirst().getName(), listeners.getLast().getName());
        assertNotEquals(listeners.getFirst().getUniqueId(), listeners.getLast().getUniqueId());
        verify(sensors).start();
        verify(weather).start();
      } finally {
        manager.stop();
      }
      verify(sensors).close();
      verify(weather).close();
    } finally {
      if (previous == null) {
        System.clearProperty("java.net.preferIPv6Addresses");
      } else {
        System.setProperty("java.net.preferIPv6Addresses", previous);
      }
    }
  }

  private EndPointServerConfig listener(String name, String networkId) {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("name", name);
    properties.put("url", "lora://radio:2/");
    properties.put("protocol", "mqtt-sn");
    properties.put("networkId", networkId);
    EndPointServerConfig config = new EndPointServerConfig(properties);
    config.getEndPointConfig().setSelectorThreadCount(1);
    return config;
  }
}
