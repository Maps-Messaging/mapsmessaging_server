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

package io.mapsmessaging.network.protocol.impl.stream;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.network.StreamSourceAddress;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.connection.StreamEndPointConnection;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.ProtocolImplFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;

public class StreamProtocolFactory extends ProtocolImplFactory {

  public StreamProtocolFactory() {
    super("stream", "Configurable outbound stream ingestion", null);
  }

  @Override
  public Protocol connect(EndPoint endPoint, String sessionId, String username, String password, Map<String, String> topicMap) throws IOException {
    if (!(endPoint.getConfig().getProtocolConfig("stream") instanceof StreamProtocolConfigDTO config)) {
      throw new IOException("Stream configuration is missing");
    }
    if (config.getTopic() == null || config.getTopic().isBlank() || config.getAssemblyType() == null
        || config.getEndianness() == null || config.getMaxBufferSize() <= 0
        || config.getLengthFieldSize() < 1 || config.getLengthFieldSize() > 4 || config.getInitialRequest() == null
        || endPoint.getConfig().getEndPointConfig() == null) {
      throw new IOException("Invalid stream configuration");
    }
    long idleTimeout = config.getTopicIdleTimeoutMillis();
    if (idleTimeout < 0 || (idleTimeout > 0 && (!config.getTopic().contains("{") || config.getSchemaName() == null
        || config.getSchemaName().isBlank() || !(endPoint.getServer() instanceof StreamEndPointConnection)))) {
      throw new IOException("topicIdleTimeoutMillis requires a managed schema-based dynamic stream topic");
    }
    String url = endPoint.getConfig().getUrl();
    boolean http = StreamSourceAddress.isHttp(url);
    boolean webSocket = StreamSourceAddress.isWebSocket(url);
    if ((http || webSocket) && (config.getResponseTimeout() <= 0 || config.getPollInterval() < 0 || endPoint.isUDP())) {
      throw new IOException("Invalid web stream configuration");
    }
    if (!http && config.getPollInterval() != 0) {
      throw new IOException("Polling requires an HTTP or HTTPS source");
    }
    if (!http && !webSocket && config.getInitialRequest().getBytes(StandardCharsets.UTF_8).length > endPoint.getConfig().getEndPointConfig().getServerWriteBufferSize()) {
      throw new IOException("Stream initial request exceeds configured write buffer");
    }
    try {
      return new StreamProtocol(endPoint, config);
    } catch (IllegalArgumentException failure) {
      throw new IOException("Invalid stream source configuration", failure);
    }
  }

  @Override
  public void create(EndPoint endPoint, Packet packet) throws IOException {
    throw new IOException("Stream protocol is an outbound connection only");
  }

  @Override
  public String getTransportType() {
    return "stream";
  }
}
