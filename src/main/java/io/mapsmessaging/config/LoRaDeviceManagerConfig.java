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

import io.mapsmessaging.config.network.SerialDeviceHelper;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.LoRaDeviceManagerConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaAbpConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaOtaaConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaP2PConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaWanConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.license.FeatureManager;
import io.mapsmessaging.lora.api.JoinMode;
import io.mapsmessaging.lora.api.LoRaWanClass;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import io.mapsmessaging.utilities.configuration.ConfigurationManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

public class LoRaDeviceManagerConfig extends LoRaDeviceManagerConfigDTO implements Config, ConfigManager {

  private transient Consumer<List<LoRaDeviceConfigDTO>> onDeviceUpdate;

  public void onDeviceUpdate(Consumer<List<LoRaDeviceConfigDTO>> listener) {
    onDeviceUpdate = listener;
  }

  public static LoRaDeviceManagerConfig getInstance() {
    return ConfigurationManager.getInstance().getConfiguration(LoRaDeviceManagerConfig.class);
  }

  public LoRaDeviceManagerConfig() {
    deviceConfigList = new ArrayList<>();
  }

  LoRaDeviceManagerConfig(ConfigurationProperties properties) {
    this();
    Object data = properties.get("data");
    if (data == null) {
      return;
    }
    List<?> entries = data instanceof List<?> list ? list : List.of(data);
    for (Object entry : entries) {
      if (!(entry instanceof ConfigurationProperties settings)) {
        throw new IllegalArgumentException("LoRaDevice.data requires modem settings");
      }
      deviceConfigList.add(parseDevice(settings));
    }
    validateDevices(deviceConfigList);
  }

  private static LoRaDeviceConfigDTO parseDevice(ConfigurationProperties settings) {
    if (settings.containsKey("networkId")) {
      throw new IllegalArgumentException("Configure networkId on the logical LoRa endpoint in NetworkManager");
    }
    LoRaDeviceConfigDTO device = new LoRaDeviceConfigDTO();
    device.setName(required(settings, "name"));
    device.setProvider(LoRaLinkProviderType.valueOf(required(settings, "provider")));
    device.setMode(WorkMode.valueOf(required(settings, "mode")));
    ConfigurationProperties serial = section(settings, "serial");
    device.setSerialDevice(SerialDeviceHelper.getSerialDeviceDTO(serial));
    device.setEchoSuppression(serial.getBooleanProperty("echoSuppression", false));

    if (settings.containsKey("p2p")) {
      ConfigurationProperties radio = section(settings, "p2p");
      required(radio, "frequencyHz");
      long frequencyHz = radio.getLongProperty("frequencyHz", Long.MIN_VALUE);
      if (frequencyHz == Long.MIN_VALUE) {
        throw new IllegalArgumentException("Invalid LoRa configuration field frequencyHz");
      }
      device.setP2p(new LoRaP2PConfigDTO(frequencyHz, integer(radio, "spreadingFactor"), integer(radio, "bandwidthIndex"),
          integer(radio, "codingRate"), integer(radio, "preambleLength"), integer(radio, "transmitPowerDbm")));
    }
    if (settings.containsKey("lorawan")) {
      device.setLorawan(parseLoRaWan(section(settings, "lorawan")));
    }
    return device;
  }

  private static LoRaWanConfigDTO parseLoRaWan(ConfigurationProperties radio) {
    JoinMode joinMode = JoinMode.valueOf(required(radio, "joinMode"));
    LoRaOtaaConfigDTO otaa = null;
    LoRaAbpConfigDTO abp = null;
    if (radio.containsKey("otaa")) {
      ConfigurationProperties credentials = section(radio, "otaa");
      otaa = new LoRaOtaaConfigDTO(required(credentials, "deviceEui"), required(credentials, "applicationEui"), required(credentials, "applicationKey"));
    }
    if (radio.containsKey("abp")) {
      ConfigurationProperties credentials = section(radio, "abp");
      abp = new LoRaAbpConfigDTO(required(credentials, "deviceAddress"), required(credentials, "networkSessionKey"), required(credentials, "applicationSessionKey"));
    }
    return new LoRaWanConfigDTO(integer(radio, "bandId"), radio.getProperty("channelMask"), LoRaWanClass.valueOf(radio.getProperty("deviceClass", "A")),
        radio.getBooleanProperty("adaptiveDataRate", false), radio.getIntProperty("dataRate", 0), joinMode, radio.getBooleanProperty("joinOnStartup", false), otaa, abp);
  }

  private static ConfigurationProperties section(ConfigurationProperties properties, String key) {
    if (properties.get(key) instanceof ConfigurationProperties section) {
      return section;
    }
    throw new IllegalArgumentException("Missing LoRa configuration section " + key);
  }

  private static String required(ConfigurationProperties properties, String key) {
    String value = properties.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException("Missing LoRa configuration field " + key);
    }
    return value;
  }

  private static int integer(ConfigurationProperties properties, String key) {
    required(properties, key);
    int value = properties.getIntProperty(key, Integer.MIN_VALUE);
    if (value == Integer.MIN_VALUE) {
      throw new IllegalArgumentException("Invalid LoRa configuration field " + key);
    }
    return value;
  }

  private static void validateDevices(List<LoRaDeviceConfigDTO> devices) {
    Set<String> names = new HashSet<>();
    for (LoRaDeviceConfigDTO device : devices) {
      if (device.getName() == null || device.getName().isBlank() || !names.add(device.getName())) {
        throw new IllegalArgumentException("LoRa devices require unique names");
      }
      SerialDeviceDTO serial = device.getSerialDevice();
      if (serial == null || ((serial.getPort() == null || serial.getPort().isBlank()) && (serial.getSerialNo() == null || serial.getSerialNo().isBlank()))) {
        throw new IllegalArgumentException("LoRa serial configuration requires port or serialNo");
      }
      LoRaWanConfigDTO wan = device.getLorawan();
      if (device.getProvider() == null || device.getMode() == null || (device.getMode() == WorkMode.P2P) != (device.getP2p() != null)
          || (device.getMode() == WorkMode.LORAWAN) != (wan != null)) {
        throw new IllegalArgumentException("LoRa provider and exactly one radio configuration matching mode are required");
      }
      if (wan != null && (wan.joinMode() == null || (wan.joinMode() == JoinMode.OTAA) != (wan.otaa() != null) || (wan.joinMode() == JoinMode.ABP) != (wan.abp() != null))) {
        throw new IllegalArgumentException("LoRaWAN credentials must match joinMode");
      }
    }
  }

  @Override
  public boolean update(BaseConfigDTO config) {
    if (!(config instanceof LoRaDeviceManagerConfigDTO next) || deviceConfigList.equals(next.getDeviceConfigList())) {
      return false;
    }
    validateDevices(next.getDeviceConfigList());
    deviceConfigList = new ArrayList<>(next.getDeviceConfigList());
    if (onDeviceUpdate != null) {
      onDeviceUpdate.accept(List.copyOf(deviceConfigList));
    }
    return true;
  }

  @Override
  public ConfigurationProperties toConfigurationProperties() {
    ConfigurationProperties properties = new ConfigurationProperties();
    if (!deviceConfigList.isEmpty()) {
      properties.put("data", deviceConfigList.stream().map(LoRaDeviceManagerConfig::packDevice).toList());
    }
    return properties;
  }

  private static ConfigurationProperties packDevice(LoRaDeviceConfigDTO device) {
    ConfigurationProperties settings = new ConfigurationProperties();
    settings.put("name", device.getName());
    settings.put("provider", device.getProvider().name());
    settings.put("mode", device.getMode().name());
    SerialDeviceDTO serial = device.getSerialDevice();
    ConfigurationProperties port = new ConfigurationProperties();
    if (serial.getPort() != null) port.put("port", serial.getPort());
    if (serial.getSerialNo() != null) port.put("serialNo", serial.getSerialNo());
    port.put("baudRate", serial.getBaudRate());
    port.put("dataBits", serial.getDataBits());
    port.put("stopBits", serial.getStopBits());
    port.put("parity", serial.getParity());
    port.put("flowControl", serial.getFlowControl());
    port.put("readTimeOut", serial.getReadTimeOut());
    port.put("writeTimeOut", serial.getWriteTimeOut());
    port.put("bufferSize", serial.getBufferSize());
    port.put("echoSuppression", device.isEchoSuppression());
    settings.put("serial", port);
    LoRaP2PConfigDTO radio = device.getP2p();
    if (radio != null) {
      settings.put("p2p", Map.of("frequencyHz", radio.frequencyHz(), "spreadingFactor", radio.spreadingFactor(), "bandwidthIndex", radio.bandwidthIndex(),
          "codingRate", radio.codingRate(), "preambleLength", radio.preambleLength(), "transmitPowerDbm", radio.transmitPowerDbm()));
    } else {
      settings.put("lorawan", packLoRaWan(device.getLorawan()));
    }
    return settings;
  }

  private static ConfigurationProperties packLoRaWan(LoRaWanConfigDTO wan) {
    ConfigurationProperties radio = new ConfigurationProperties();
    radio.put("bandId", wan.bandId());
    if (wan.channelMask() != null) radio.put("channelMask", wan.channelMask());
    radio.put("deviceClass", wan.deviceClass().name());
    radio.put("adaptiveDataRate", wan.adaptiveDataRate());
    radio.put("dataRate", wan.dataRate());
    radio.put("joinMode", wan.joinMode().name());
    radio.put("joinOnStartup", wan.joinOnStartup());
    if (wan.joinMode() == JoinMode.OTAA) {
      LoRaOtaaConfigDTO otaa = wan.otaa();
      radio.put("otaa", Map.of("deviceEui", otaa.deviceEui(), "applicationEui", otaa.applicationEui(), "applicationKey", otaa.applicationKey()));
    } else {
      LoRaAbpConfigDTO abp = wan.abp();
      radio.put("abp", Map.of("deviceAddress", abp.deviceAddress(), "networkSessionKey", abp.networkSessionKey(), "applicationSessionKey", abp.applicationSessionKey()));
    }
    return radio;
  }

  @Override
  public ConfigManager load(FeatureManager featureManager) {
    return new LoRaDeviceManagerConfig(ConfigurationManager.getInstance().getProperties(getName()));
  }

  @Override
  public void save() throws IOException {
    ConfigurationManager.getInstance().saveConfiguration(getName(), toConfigurationProperties());
  }

  @Override
  public String getName() {
    return "LoRaDevice";
  }
}
