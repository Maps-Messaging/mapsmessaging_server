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

import java.util.LinkedHashMap;
import java.util.Map;

@Data
@EqualsAndHashCode(callSuper = true)
@Schema(description = "Configuration for a generic external stream source.")
public class StreamProtocolConfigDTO extends ProtocolConfigDTO {

  public StreamProtocolConfigDTO() {
    super("stream");
  }

  @Schema(description = "Local topic, or a TopicNameCompiler template when schemaName is configured", requiredMode = Schema.RequiredMode.REQUIRED, minLength = 1, example = "/stream/gps")
  protected String topic = "";

  @Schema(description = "Optional name or ID of an existing registered schema", defaultValue = "")
  protected String schemaName = "";

  @Schema(description = "Optional JsonQuery selecting one JSON object or an array of objects from the decoded schema payload. Requires schemaName.", defaultValue = "")
  protected String eventQuery = "";

  @Schema(description = "Frame assembly. AUTO selects LINE for raw streams, whole datagrams/WebSocket messages, complete HTTP poll responses, and SSE or lines for continuous HTTP.", defaultValue = "AUTO")
  protected StreamAssemblyType assemblyType = StreamAssemblyType.AUTO;

  @Schema(description = "Maximum assembled payload size in bytes", minimum = "1", defaultValue = "65535")
  protected int maxBufferSize = 65535;

  @Schema(description = "Length prefix width in bytes", minimum = "1", maximum = "4", defaultValue = "4")
  protected int lengthFieldSize = 4;

  @Schema(description = "Length prefix byte order", defaultValue = "BIG")
  protected StreamEndianness endianness = StreamEndianness.BIG;

  @Schema(description = "Optional UTF-8 request sent once after each raw connection or WebSocket upgrade")
  protected String initialRequest = "";

  @Schema(description = "HTTP request method; WebSocket upgrades always use GET", defaultValue = "GET")
  protected String httpMethod = "GET";

  @Schema(description = "Additional HTTP or WebSocket upgrade request headers")
  protected Map<String, String> httpHeaders = new LinkedHashMap<>();

  @Schema(description = "Optional UTF-8 HTTP request body")
  protected String httpBody = "";

  @Schema(description = "Milliseconds between successful HTTP polls; zero selects continuous HTTP streaming", minimum = "0", defaultValue = "0")
  protected long pollInterval = 0;

  @Schema(description = "Idle timeout for explicitly owned dynamic topics in milliseconds; zero disables retirement", minimum = "0", defaultValue = "0")
  protected long topicIdleTimeoutMillis = 0;

  @Schema(description = "Delay in milliseconds before the initial connection. -1 chooses a random delay between 10000 and 30000; zero starts immediately.", minimum = "-1", defaultValue = "-1")
  protected long initialDelay = -1;

  @Schema(description = "HTTP response or WebSocket upgrade timeout in milliseconds", minimum = "1", defaultValue = "30000")
  protected long responseTimeout = 30000;

  @Schema(description = "Optional requested WebSocket subprotocol")
  protected String webSocketSubprotocol = "";
}
