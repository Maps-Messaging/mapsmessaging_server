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

package io.mapsmessaging.network.protocol.impl.http;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamAssemblyType;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.protocol.impl.stream.StreamAssembler;
import io.mapsmessaging.network.protocol.impl.stream.StreamPayloadHandler;
import io.mapsmessaging.network.protocol.impl.stream.StreamWireClient;
import org.eclipse.jetty.http.HttpVersion;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Map;

public final class HttpStreamClient implements StreamWireClient, HttpResponseListener {

  private final byte[] request;
  private final HttpResponseDecoder decoder;
  private final StreamPayloadHandler publisher;
  private final StreamAssembler assembler;
  private final StreamProtocolConfigDTO config;
  private final ByteArrayOutputStream document;
  private SseEventDecoder sse;
  private boolean ready;

  public HttpStreamClient(URI uri, StreamProtocolConfigDTO config, StreamPayloadHandler publisher) throws IOException {
    this.config = config;
    this.publisher = publisher;
    if (config.getHttpBody() == null || config.getHttpMethod() == null || !config.getInitialRequest().isEmpty()) {
      throw new IOException("HTTP sources require httpMethod/httpBody; initialRequest is for raw streams or WebSockets");
    }
    byte[] body = config.getHttpBody().getBytes(StandardCharsets.UTF_8);
    if (body.length > config.getMaxBufferSize()) {
      throw new IOException("HTTP request body exceeds stream payload limit");
    }
    request = HttpRequestEncoder.request(uri, config.getHttpMethod(), config.getHttpHeaders(), body);
    decoder = new HttpResponseDecoder(this, false, "HEAD".equalsIgnoreCase(config.getHttpMethod()));
    boolean whole = config.getAssemblyType() == StreamAssemblyType.NOOP
        || (config.getAssemblyType() == StreamAssemblyType.AUTO && config.getPollInterval() > 0);
    document = whole ? new ByteArrayOutputStream() : null;
    assembler = new StreamAssembler(config.getAssemblyType(), config.getMaxBufferSize(), config.getLengthFieldSize(), config.getEndianness(), false);
  }

  @Override
  public byte[] request() {
    return request.clone();
  }

  @Override
  public void receive(Packet packet) throws IOException {
    decoder.accept(packet.getRawBuffer());
    if (decoder.isComplete() && packet.hasRemaining()) {
      throw new IOException("Unexpected bytes after HTTP response");
    }
  }

  @Override
  public void endOfInput() throws IOException {
    decoder.endOfInput();
  }

  @Override
  public boolean isReady() {
    return ready;
  }

  @Override
  public boolean isComplete() {
    return decoder.isComplete();
  }

  @Override
  public void onHeaders(HttpVersion version, int status, Map<String, String> headers) throws IOException {
    if (status < 200 || status >= 300) {
      throw new IOException("HTTP stream returned status " + status);
    }
    String encoding = headers.getOrDefault("content-encoding", "identity");
    if (!"identity".equalsIgnoreCase(encoding.trim())) {
      throw new IOException("Unsupported HTTP content encoding " + encoding);
    }
    String transfer = headers.getOrDefault("transfer-encoding", "identity");
    if (!"chunked".equalsIgnoreCase(transfer.trim()) && !"identity".equalsIgnoreCase(transfer.trim())) {
      throw new IOException("Unsupported HTTP transfer encoding " + transfer);
    }
    if (document == null && config.getAssemblyType() == StreamAssemblyType.AUTO
        && headers.getOrDefault("content-type", "").toLowerCase(Locale.ROOT).split(";", 2)[0].trim().equals("text/event-stream")) {
      sse = new SseEventDecoder(config.getMaxBufferSize());
    }
    ready = true;
  }

  @Override
  public void onContent(ByteBuffer content) throws IOException {
    if (document != null) {
      if ((long) document.size() + content.remaining() > config.getMaxBufferSize()) {
        throw new IOException("HTTP response exceeds stream payload limit");
      }
      byte[] bytes = new byte[content.remaining()];
      content.get(bytes);
      document.writeBytes(bytes);
    } else if (sse != null) {
      sse.accept(content, publisher);
    } else {
      assembler.accept(content, publisher);
    }
  }

  @Override
  public void onComplete() throws IOException {
    if (document != null) {
      if (document.size() > 0) {
        publisher.complete(document.toByteArray());
      }
    } else if (sse == null) {
      assembler.finish(publisher);
    }
  }
}
