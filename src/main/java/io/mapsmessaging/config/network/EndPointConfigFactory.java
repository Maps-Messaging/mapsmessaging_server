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

package io.mapsmessaging.config.network;

import io.mapsmessaging.config.Config;
import io.mapsmessaging.config.auth.SaslConfig;
import io.mapsmessaging.config.network.impl.*;
import io.mapsmessaging.config.protocol.impl.*;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.ProtocolConfigDTO;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class EndPointConfigFactory {

  private static final String PROTOCOL_KEY = "protocol";
  private static final String PROTOCOLS_KEY = "protocols";
  private static final String SATELLITE_KEY = "satellite";


  public static boolean update(EndPointServerConfigDTO orig, EndPointServerConfigDTO upd) {
    boolean hasChanged = false;

      if (!orig.getName().equals(upd.getName())) {
        orig.setName(upd.getName());
        hasChanged = true;
      }
      if (!orig.getAuthenticationRealm().equals(upd.getAuthenticationRealm())) {
        orig.setAuthenticationRealm(upd.getAuthenticationRealm());
        hasChanged = true;
      }
      if (orig.getBacklog() != upd.getBacklog()) {
        orig.setBacklog(upd.getBacklog());
        hasChanged = true;
      }
      if (orig.getSelectorTaskWait() != upd.getSelectorTaskWait()) {
        orig.setSelectorTaskWait( upd.getSelectorTaskWait() );
        hasChanged = true;
      }

      if(orig.getEndPointConfig() != null && ((Config)orig.getEndPointConfig() ).update(upd.getEndPointConfig())){
        hasChanged = true;
      }
      if(orig.getSaslConfig() != null && ((Config)orig.getSaslConfig() ).update(upd.getSaslConfig())){
        hasChanged = true;
      }

    return hasChanged;
  }

  public static void pack(ConfigurationProperties config, EndPointServerConfigDTO server){
    config.put("name", server.getName());
    config.put("url", server.getUrl());
    config.put("backlog", server.getBacklog());
    config.put("selectorTaskWait", server.getSelectorTaskWait());
    config.put("auth", server.getAuthenticationRealm());
    config.put(PROTOCOLS_KEY, packProtocolConfig(server)); // ToDo - Convert to Configuration props
    if (server.getEndPointConfig() instanceof LoRaEndPointConfig loRaConfig) {
      config.putAll(loRaConfig.toConfigurationProperties().getMap());
    } else if (server.getEndPointConfig() instanceof Config endpointConfig) {
      config.put("endPoint", endpointConfig.toConfigurationProperties());
    }
    if(server.getSaslConfig() != null) {
      config.put("saslConfig", ((Config)server.getSaslConfig()).toConfigurationProperties());
    }
  }

  public static void unpack(ConfigurationProperties config, EndPointServerConfigDTO server) {
    unpack(config, server, null);
  }

  public static void unpack(ConfigurationProperties config, EndPointServerConfigDTO server, String transportUrl) {
    server.setName(config.getProperty("name"));
    server.setUrl(config.getProperty("url"));
    if(server.getUrl() == null){
      String url = config.getProperty(PROTOCOL_KEY)+"://localhost:0";
      server.setUrl(url);
    }

    server.setBacklog(config.getIntProperty("backlog", server.getBacklog()));
    server.setSelectorTaskWait(config.getIntProperty("selectorTaskWait", config.getIntProperty("taskWait", server.getSelectorTaskWait())));
    server.setAuthenticationRealm(config.getProperty("auth", ""));

    String endpointUrl = transportUrl == null ? server.getUrl() : transportUrl;
    server.setEndPointConfig(endpointUrl != null ? createEndPointConfig(endpointUrl, config) : null);

    ConfigurationProperties saslConfiguration = (ConfigurationProperties) config.get("sasl");
    if (saslConfiguration != null) {
      server.setSaslConfig(new SaslConfig(saslConfiguration));
    }

    if(config.containsKey(PROTOCOL_KEY)) {
      loadDefaultProtocols(config, server, config.getProperty(PROTOCOL_KEY));
    }
    else if(config.containsKey(PROTOCOLS_KEY)) {
      Object obj =  config.get(PROTOCOLS_KEY);
      if(obj instanceof List){
        List<ConfigurationProperties> protocolConfig = (List<ConfigurationProperties>) config.get(PROTOCOLS_KEY);
        loadSpecificProtocols(server, protocolConfig);
      }
      else{
        List<ConfigurationProperties> protocolConfig = List.of((ConfigurationProperties) obj);
        loadSpecificProtocols(server, protocolConfig);
      }
    }
    else{
      loadDefaultProtocols(config, server,"loop");
    }


  }

  private static void loadSpecificProtocols(EndPointServerConfigDTO server, List<ConfigurationProperties> protocolConfig) {
    List<ProtocolConfigDTO> protocolConfigs = new ArrayList<>();
    for(ConfigurationProperties prop : protocolConfig) {
      String type = prop.getProperty("type");
      protocolConfigs.add(createProtocolConfig(type, prop));
    }
    server.setProtocolConfigs(protocolConfigs);
  }

  private static void loadDefaultProtocols(ConfigurationProperties config, EndPointServerConfigDTO server, String protocol) {
    if (protocol != null && !protocol.isEmpty()) {
      String[] protocolArray = protocol.split(",");
      List<String> protocolList = new ArrayList<>();
      for (String protocolName : protocolArray) {
        if (protocolName.equalsIgnoreCase("all")) {
          protocolList.clear();
          if (server.getEndPointConfig() instanceof UdpConfig) {
            protocolList.add("coap");
            protocolList.add("mqtt-sn");
          } else {
            protocolList.add("amqp");
            protocolList.add("mqtt");
            protocolList.add("stomp");
            protocolList.add("nats");
            protocolList.add("ws");
          }
          break;
        } else {
          if(protocolName.equalsIgnoreCase("nmea")) {
            protocolName = "NMEA-0183";
          }
          protocolList.add(protocolName);
        }
      }

      List<ProtocolConfigDTO> protocolConfigs = new ArrayList<>();
      for (String protocolName : protocolList) {
        ProtocolConfigDTO protocolConfig = createProtocolConfig(protocolName.trim(), config);
        protocolConfigs.add(protocolConfig);
      }
      server.setProtocolConfigs(protocolConfigs);
    }
  }

  private static List<ConfigurationProperties> packProtocolConfig(EndPointServerConfigDTO server) {
    List<ConfigurationProperties> protocolConfigs = new ArrayList<>();
    server.getProtocolConfigs().stream().filter(Config.class::isInstance).map(Config.class::cast)
        .map(Config::toConfigurationProperties)
        .forEachOrdered(protocolConfigs::add);
    return protocolConfigs;
  }
  private static EndPointConfigDTO createEndPointConfig(String url, ConfigurationProperties properties) {
    String u = url.toLowerCase();
    if (u.startsWith("shm:")) {
      return new ShmConfig(properties);
    }
    if (u.startsWith("rdma:")) {
      return new RdmaConfig(properties);
    }
    if (u.startsWith("tcp") || u.startsWith("ws")) {
      return new TcpConfig(properties);
    }
    if (u.startsWith("ssl") || u.startsWith("wss")) {
      return new TlsConfig(properties);
    }
    if (u.startsWith("lora://")) {
      return new LoRaEndPointConfig(url, properties);
    }
    if (u.startsWith("udp") || u.startsWith("hmac")) {
      return new UdpConfig(properties);
    }
    if (u.startsWith("dtls")) {
      return new DtlsConfig(properties);
    }
    if (u.startsWith("serial")) {
      return new SerialConfig(properties);
    }
    if (u.startsWith("canbus")) {
      return new CanbusConfig(properties);
    }
    if (u.startsWith(SATELLITE_KEY)) return new EndPointConfigDTO(SATELLITE_KEY); // placeholder
    return null;
  }

  private static ProtocolConfigDTO createProtocolConfig(String protocol, ConfigurationProperties config) {
    String p = protocol.toLowerCase(Locale.ROOT);
    return switch (p) {
      case "mqtt-v5" -> new MqttConfig(config);
      case "mqtt-v3" -> new MqttConfig(config);
      case "mqtt" -> new MqttConfig(config);
      case "amqp" -> new AmqpConfig(config);
      case "stomp" -> new StompConfig(config);
      case "nats" -> new NatsConfig(config);
      case "semtech" -> new SemtechConfig(config);
      case "mqtt-sn" -> new MqttSnConfig(config);
      case "coap" -> new CoapConfig(config);
      case "nmea-0183" -> new NmeaConfig(config);
      case "echo" -> new EchoProtocolConfig(config);
      case "cot" -> new CotProtocolConfig(config);
      case "stream" -> new StreamProtocolConfig(config);
      case "stogi" -> new StoGiConfig(config);
      case SATELLITE_KEY -> new SatelliteConfig(config);
      case "mavlink" -> new MavlinkConfig(config);
      case "n2k" -> new N2kProtocolConfig(config);
      case "canaerospace" -> new CanAerospaceProtocolConfig(config);
      case "ws", "wss" -> new WebSocketConfig(config);
      default -> new ExtensionConfig(config);
    };
  }

  private EndPointConfigFactory() {}
}
