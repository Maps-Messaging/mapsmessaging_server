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
import io.mapsmessaging.config.network.impl.UdpConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.configuration.file.FileYamlPropertyManager;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaP2PConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.lora.api.JoinMode;
import io.mapsmessaging.lora.api.LoRaWanConfig;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.lora.dto.LoRaLinkCreateRequest;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.yaml.snakeyaml.Yaml;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class LoRaConfigurationTest {

  private static final String URL = "lora://radio:2/";
  private static final String ABP = """
      data:
        name: radio
        provider: FEATHER_AT
        mode: LORAWAN
        serial: {port: simulated, baudRate: 115200, dataBits: 8, stopBits: 1, parity: N}
        lorawan:
          bandId: 6
          channelMask: "0002"
          deviceClass: A
          adaptiveDataRate: false
          dataRate: 3
          joinMode: ABP
          abp:
            deviceAddress: "26011ABC"
            networkSessionKey: "11111111111111111111111111111111"
            applicationSessionKey: "22222222222222222222222222222222"
      """;

  private static ConfigurationProperties yaml(String text) {
    Map<String, Object> values = new Yaml().load(text);
    return new ConfigurationProperties(values);
  }

  private static ConfigurationProperties resource(String source, String name) throws IOException {
    String text = Files.readString(Path.of("src", source, "resources", name + ".yaml"));
    return new TestFileManager().read(name, text);
  }

  private static final class TestFileManager extends FileYamlPropertyManager {
    private ConfigurationProperties read(String name, String text) {
      parseAndLoadYaml(name, text);
      return getProperties(name);
    }
  }

  private static ConfigurationProperties reload(ConfigurationProperties configuration) {
    return yaml(new Yaml().dump(configuration.getMap()));
  }

  @ParameterizedTest
  @ValueSource(strings = {"main", "test"})
  void physical_yaml_maps_both_modes_and_round_trips(String source) throws IOException {
    LoRaDeviceManagerConfig config = new LoRaDeviceManagerConfig(resource(source, "LoRaDevice"));
    assertEquals(2, config.getDeviceConfigList().size());
    LoRaDeviceConfigDTO p2p = config.getDeviceConfigList().getFirst();
    LoRaLinkCreateRequest link = LoRaModemConfig.linkRequest(p2p);
    assertEquals(LoRaLinkProviderType.RAK_AT, link.getProviderType());
    assertNotNull(link.getRakAtProviderConfig());
    assertEquals(WorkMode.P2P, link.getInitialWorkMode());
    assertEquals(115200, link.getSerialTransportConfig().getBaudRate());
    assertEquals(250, link.getSerialTransportConfig().getReadTimeoutMillis());
    assertTrue(link.getSerialTransportConfig().isEchoSuppression());
    assertEquals(915000000L, LoRaModemConfig.p2p(p2p.getP2p()).getFrequencyHz());
    LoRaDeviceConfigDTO wan = config.getDeviceConfigList().getLast();
    assertNotNull(wan.getSerialDevice().getSerialNo());
    assertTrue(wan.getLorawan().joinOnStartup());
    LoRaWanConfig settings = LoRaModemConfig.loRaWan(wan.getLorawan());
    assertEquals("0002", settings.getChannelMask());
    assertEquals(JoinMode.OTAA, settings.getJoinMode());
    assertEquals("0011223344556677", settings.getOtaaCredentials().getDeviceEui());
    assertNull(settings.getAbpCredentials());
    assertFalse(new ObjectMapper().writeValueAsString(config).contains("<application-key>"));
    ConfigurationProperties packed = config.toConfigurationProperties();
    assertFalse(packed.getMap().toString().contains("networkId"));
    assertEquals(config.getDeviceConfigList(), new LoRaDeviceManagerConfig(reload(packed)).getDeviceConfigList());
  }

  @Test
  void abp_credentials_persist_without_being_exposed_by_rest_or_to_string() throws IOException {
    LoRaDeviceManagerConfig config = new LoRaDeviceManagerConfig(yaml(ABP));
    LoRaDeviceConfigDTO device = config.getDeviceConfigList().getFirst();
    assertFalse(device.getLorawan().joinOnStartup());
    assertEquals(LoRaLinkProviderType.FEATHER_AT, LoRaModemConfig.linkRequest(device).getProviderType());
    LoRaWanConfig wan = LoRaModemConfig.loRaWan(device.getLorawan());
    assertEquals(JoinMode.ABP, wan.getJoinMode());
    assertEquals(3, wan.getDataRate());
    assertNull(wan.getOtaaCredentials());
    assertEquals("26011ABC", wan.getAbpCredentials().getDeviceAddress());
    String representation = new ObjectMapper().writeValueAsString(config) + device;
    assertFalse(representation.contains(wan.getAbpCredentials().getNetworkSessionKey()));
    assertFalse(representation.contains(wan.getAbpCredentials().getApplicationSessionKey()));
    LoRaDeviceManagerConfig copy = new LoRaDeviceManagerConfig(reload(config.toConfigurationProperties()));
    assertFalse(config.update(copy));
    assertTrue(config.update(new LoRaDeviceManagerConfig(yaml(ABP.replace("dataRate: 3", "dataRate: 4")))));
    assertEquals(4, config.getDeviceConfigList().getFirst().getLorawan().dataRate());
  }

  @ParameterizedTest
  @ValueSource(strings = {"9.15E8", "'9.15E8'", "915000000"})
  void reads_integral_radio_values_across_numeric_representations(String frequency) {
    ConfigurationProperties settings = yaml("""
        data:
          name: radio
          provider: RAK_AT
          mode: P2P
          serial: {port: simulated}
          p2p: {frequencyHz: %s, spreadingFactor: 7.0, bandwidthIndex: 0.0, codingRate: 0.0, preambleLength: 8.0, transmitPowerDbm: 14.0}
        """.formatted(frequency));
    LoRaDeviceConfigDTO device = new LoRaDeviceManagerConfig(settings).getDeviceConfigList().getFirst();
    assertEquals(new LoRaP2PConfigDTO(915000000L, 7, 0, 0, 8, 14), device.getP2p());
  }

  @Test
  void reads_decimal_lora_wan_settings_and_endpoint_addresses() {
    LoRaDeviceManagerConfig config = new LoRaDeviceManagerConfig(yaml(ABP.replace("bandId: 6", "bandId: 6.0")));
    assertEquals(6, config.getDeviceConfigList().getFirst().getLorawan().bandId());
    LoRaEndPointConfig endpoint = new LoRaEndPointConfig(URL, yaml("networkId: 19793.0\nfPort: 10.0"));
    assertEquals(0x4D51, endpoint.getNetworkId());
    assertEquals(10, endpoint.getFPort());
  }

  @ParameterizedTest
  @ValueSource(strings = {"", "bandId: ''", "bandId: bad"})
  void rejects_missing_or_invalid_band_id(String field) {
    assertThrows(IllegalArgumentException.class, () -> new LoRaDeviceManagerConfig(yaml(ABP.replace("bandId: 6", field))));
  }

  @Test
  void rejects_invalid_physical_configuration() {
    for (String text : List.of(ABP.replace("FEATHER_AT", "INVALID"), ABP.replace("mode: LORAWAN", "mode: P2P"),
        ABP.replace("joinMode: ABP", "joinMode: OTAA"), ABP.replace("port: simulated,", ""), ABP.replace("name: radio", "name: radio\n  networkId: 42"),
        ABP.replace("networkSessionKey:", "wrong:"))) {
      assertThrows(IllegalArgumentException.class, () -> new LoRaDeviceManagerConfig(yaml(text)));
    }
    ConfigurationProperties entry = (ConfigurationProperties) yaml(ABP).get("data");
    ConfigurationProperties duplicate = new ConfigurationProperties(Map.of("data", List.of(entry, entry)));
    assertThrows(IllegalArgumentException.class, () -> new LoRaDeviceManagerConfig(duplicate));
  }

  @Test
  void network_examples_bind_physical_names_and_round_trip() throws IOException {
    List<LoRaDeviceConfigDTO> devices = new LoRaDeviceManagerConfig(resource("main", "LoRaDevice")).getDeviceConfigList();
    List<?> data = assertInstanceOf(List.class, resource("main", "NetworkManager").get("data"));
    int count = 0;
    for (Object entry : data) {
      ConfigurationProperties properties = (ConfigurationProperties) entry;
      if (!properties.getProperty("url", "").startsWith("lora://")) {
        continue;
      }
      assertFalse(properties.getBooleanProperty("advertiseGateway", false));
      EndPointServerConfig endpoint = new EndPointServerConfig(properties);
      LoRaEndPointConfig config = assertInstanceOf(LoRaEndPointConfig.class, endpoint.getEndPointConfig());
      assertTrue(devices.stream().anyMatch(device -> endpoint.getUrl().startsWith("lora://" + device.getName() + ":")));
      assertEquals(count == 1 ? 0x4D51 : 0x4D50, config.getNetworkId());
      assertEquals(count == 2 ? 10 : 1, config.getFPort());
      assertNotNull(endpoint.getProtocolConfig(count == 1 ? "mavlink" : "mqtt-sn"));
      EndPointServerConfig restored = new EndPointServerConfig(reload(endpoint.toConfigurationProperties()));
      assertEquals(endpoint.getUrl(), restored.getUrl());
      assertEquals(endpoint.getProtocols(), restored.getProtocols());
      assertEquals(config, restored.getEndPointConfig());
      count++;
    }
    assertEquals(3, count);
  }

  @Test
  void network_id_separates_identical_device_addresses_during_load_and_update() {
    String entries = """
        data:
          - {name: sensors, url: 'lora://radio:2/', protocol: mqtt-sn}
          - {name: drones, url: 'lora://radio:2/', networkId: '0x4D51', protocol: mavlink}
        """;
    NetworkManagerConfig manager = new NetworkManagerConfig(yaml(entries));
    NetworkManagerConfig copy = new NetworkManagerConfig(reload(manager.toConfigurationProperties()));
    assertEquals(2, copy.getEndPointServerConfigList().size());
    assertThrows(IllegalArgumentException.class, () -> new NetworkManagerConfig(yaml(entries.replace("'0x4D51'", "19792"))));
    EndPointServerConfig conflict = new EndPointServerConfig(yaml("name: drones\nurl: lora://radio:2/\nprotocol: mavlink"));
    assertThrows(IllegalArgumentException.class, () -> manager.update(conflict));
    LoRaEndPointConfigDTO drones = (LoRaEndPointConfigDTO) manager.getEndPointServerConfigList().getLast().getEndPointConfig();
    assertEquals(0x4D51, drones.getNetworkId());
  }

  @Test
  void endpoint_defaults_updates_and_json_type() throws IOException {
    LoRaEndPointConfig config = new LoRaEndPointConfig(URL, new ConfigurationProperties());
    assertEquals(0x4D50, config.getNetworkId());
    assertEquals(1, config.getFPort());
    assertFalse(config.isConfirmed());
    LoRaEndPointConfig next = new LoRaEndPointConfig(URL, yaml("networkId: '0xFFFF'\nfPort: 223\nconfirmed: true\npacketReuseTimeout: 2400"));
    assertTrue(config.update(next));
    assertFalse(config.update(next));
    assertEquals(2400, config.getPacketReuseTimeout());
    assertEquals(65535, config.getNetworkId());
    assertTrue(config.isConfirmed());
    ObjectMapper mapper = new ObjectMapper();
    String json = mapper.writeValueAsString(config);
    assertFalse(json.contains("\"fport\""));
    LoRaEndPointConfigDTO dto = assertInstanceOf(LoRaEndPointConfigDTO.class, mapper.readValue(json, EndPointConfigDTO.class));
    assertEquals(223, dto.getFPort());
    assertEquals(65535, dto.getNetworkId());
    assertEquals(0, new LoRaEndPointConfig("lora://radio:254/", yaml("networkId: 0")).getNetworkId());
    assertInstanceOf(UdpConfig.class, new EndPointServerConfig(yaml("url: udp://localhost:1234/\nprotocol: mqtt-sn")).getEndPointConfig());
  }

  @ParameterizedTest
  @ValueSource(strings = {"networkId: -1", "networkId: 65536", "networkId: '0x10000'", "networkId: bad", "networkId: 4294987089",
      "fPort: 4294967306", "fPort: 0", "fPort: 224", "fPort: bad"})
  void rejects_invalid_endpoint_fields(String yaml) {
    assertThrows(IllegalArgumentException.class, () -> new LoRaEndPointConfig(URL, yaml(yaml)));
  }

  @ParameterizedTest
  @ValueSource(strings = {"lora://radio/", "lora://radio:0/", "lora://radio:255/", "lora://radio:abc/", "lora://:1/"})
  void rejects_invalid_local_address(String url) {
    assertThrows(IllegalArgumentException.class, () -> new LoRaEndPointConfig(url, new ConfigurationProperties()));
  }
}
