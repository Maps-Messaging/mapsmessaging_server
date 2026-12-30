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

package io.mapsmessaging.dto.rest.config.protocol;

import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.destination.MessageOverrideDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.*;
import io.swagger.v3.oas.annotations.media.DiscriminatorMapping;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;
import lombok.NoArgsConstructor;

@JsonTypeInfo(use = JsonTypeInfo.Id.NAME, include = JsonTypeInfo.As.PROPERTY, property = "type")
@JsonSubTypes({
    @JsonSubTypes.Type(value = AmqpConfigDTO.class, name = "amqp"),
    @JsonSubTypes.Type(value = CoapConfigDTO.class, name = "coap"),
    @JsonSubTypes.Type(value = CotProtocolConfigDTO.class, name = "cot"),
    @JsonSubTypes.Type(value = StreamProtocolConfigDTO.class, name = "stream"),
    @JsonSubTypes.Type(value = LoRaProtocolConfigDTO.class, name = "lora"),
    @JsonSubTypes.Type(value = MqttConfigDTO.class, name = "mqtt"),
    @JsonSubTypes.Type(value = MavlinkConfigDTO.class, name = "mavlink"),
    @JsonSubTypes.Type(value = MqttSnConfigDTO.class, name = "mqtt-sn"),
    @JsonSubTypes.Type(value = NmeaConfigDTO.class, name = "NMEA-0183"),
    @JsonSubTypes.Type(value = SatelliteConfigDTO.class, name = "satellite"),
    @JsonSubTypes.Type(value = StoGiConfigDTO.class, name = "orbcomm"),
    @JsonSubTypes.Type(value = SemtechConfigDTO.class, name = "semtech"),
    @JsonSubTypes.Type(value = StompConfigDTO.class, name = "stomp"),
    @JsonSubTypes.Type(value = WebSocketConfigDTO.class, name = "ws"),
    @JsonSubTypes.Type(value = ExtensionConfigDTO.class, name = "extension"),
    @JsonSubTypes.Type(value = NatsConfigDTO.class, name = "nats"),
    @JsonSubTypes.Type(value = N2KConfigDTO.class, name = "n2k"),
    @JsonSubTypes.Type(value = CanAerospaceConfigDTO.class, name = "canaerospace"),
})
@Schema(
    description = "Abstract base class for all protocol configurations",
    discriminatorProperty = "type",
    discriminatorMapping = {
        @DiscriminatorMapping(value = "amqp", schema = AmqpConfigDTO.class),
        @DiscriminatorMapping(value = "coap", schema = CoapConfigDTO.class),
        @DiscriminatorMapping(value = "cot", schema = CotProtocolConfigDTO.class),
        @DiscriminatorMapping(value = "stream", schema = StreamProtocolConfigDTO.class),
        @DiscriminatorMapping(value = "lora", schema = LoRaProtocolConfigDTO.class),
        @DiscriminatorMapping(value = "mqtt", schema = MqttConfigDTO.class),
        @DiscriminatorMapping(value = "mqtt-v3", schema = MqttConfigDTO.class),
        @DiscriminatorMapping(value = "mqtt-v5", schema = MqttConfigDTO.class),
        @DiscriminatorMapping(value = "mavlink", schema = MavlinkConfigDTO.class),
        @DiscriminatorMapping(value = "mqtt-sn", schema = MqttSnConfigDTO.class),
        @DiscriminatorMapping(value = "mqttV5", schema = MqttConfigDTO.class),
        @DiscriminatorMapping(value = "NMEA-0183", schema = NmeaConfigDTO.class),
        @DiscriminatorMapping(value = "satellite", schema = SatelliteConfigDTO.class),
        @DiscriminatorMapping(value = "orbcomm", schema = StoGiConfigDTO.class),
        @DiscriminatorMapping(value = "semtech", schema = SemtechConfigDTO.class),
        @DiscriminatorMapping(value = "stomp", schema = StompConfigDTO.class),
        @DiscriminatorMapping(value = "ws", schema = WebSocketConfigDTO.class),
        @DiscriminatorMapping(value = "nats", schema = NatsConfigDTO.class),
        @DiscriminatorMapping(value = "extension", schema = ExtensionConfigDTO.class),
        @DiscriminatorMapping(value = "n2k", schema = N2KConfigDTO.class),
        @DiscriminatorMapping(value = "canaerospace", schema = CanAerospaceConfigDTO.class),

    },
    requiredProperties = {"type"},
    additionalProperties = Schema.AdditionalPropertiesValue.TRUE,
    additionalPropertiesSchema = Object.class,
    schemaResolution = Schema.SchemaResolution.INLINE
)

@Data
@EqualsAndHashCode(callSuper = false)
@NoArgsConstructor
public class ProtocolConfigDTO extends BaseConfigDTO {

  public ProtocolConfigDTO(String type) {
    this.type = type;
  }

  @Schema(
      description = "Type of the protocol configuration",
      example = "mqtt",
      allowableValues = {
          "amqp",
          "coap",
          "cot",
          "stream",
          "lora",
          "loop",
          "mqtt",
          "mqtt-sn",
          "nats",
          "NMEA-0183",
          "orbcomm",
          "satellite",
          "semtech",
          "stomp",
          "ws",
          "mavlink",
          "extension",
          "n2k",
          "canaerospace"
      },
      requiredMode = Schema.RequiredMode.REQUIRED,
      nullable = false,
      type = "string"
  )
  protected String type;

  @Schema(
      description = "Enable support for the PROXY protocol (v1/v2) on incoming connections",
      example = "false",
      defaultValue = "false",
      requiredMode = Schema.RequiredMode.REQUIRED,
      nullable = false
  )
  protected boolean proxyProtocol = false;

  @Schema(
      description = "Remote authentication configuration for this protocol. " +
          "Used when the protocol establishes outbound or proxied connections.",
      requiredMode = Schema.RequiredMode.NOT_REQUIRED,
      nullable = true
  )
  protected ConnectionAuthConfigDTO remoteAuthConfig;

  @Schema(
      description = "Message default overrides applied to messages handled by this protocol",
      requiredMode = Schema.RequiredMode.NOT_REQUIRED,
      nullable = true
  )
  protected MessageOverrideDTO messageDefaults;
}

