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

package io.mapsmessaging.dto.rest.config.protocol.impl;

import io.mapsmessaging.dto.rest.config.protocol.ProtocolConfigDTO;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.EqualsAndHashCode;

@Data
@EqualsAndHashCode(callSuper = true)
@Schema(description = "Configuration for a generic external stream source.")
public class StreamProtocolConfigDTO extends ProtocolConfigDTO {

  public StreamProtocolConfigDTO() {
    super("stream");
  }

  @Schema(description = "Local destination topic", requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, example = "/stream/gps")
  protected String topic = "";

  @Schema(description = "Frame assembly. AUTO selects LINE for streams and NOOP for datagrams.", defaultValue = "AUTO")
  protected StreamAssemblyType assemblyType = StreamAssemblyType.AUTO;

  @Schema(description = "Maximum assembled payload size in bytes", minimum = "1", defaultValue = "65535")
  protected int maxBufferSize = 65535;

  @Schema(description = "Length prefix width in bytes", minimum = "1", maximum = "4", defaultValue = "4")
  protected int lengthFieldSize = 4;

  @Schema(description = "Length prefix byte order", defaultValue = "BIG")
  protected StreamEndianness endianness = StreamEndianness.BIG;

  @Schema(description = "Optional UTF-8 request sent once after each connection is established")
  protected String initialRequest = "";
}
