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

package io.mapsmessaging.network.protocol.impl.websockets.endpoint;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.protocol.impl.http.HttpRequestEncoder;
import io.mapsmessaging.network.protocol.impl.http.HttpResponseDecoder;
import io.mapsmessaging.network.protocol.impl.http.HttpResponseListener;
import io.mapsmessaging.network.protocol.impl.stream.StreamAssembler;
import io.mapsmessaging.network.protocol.impl.stream.StreamFrameSender;
import io.mapsmessaging.network.protocol.impl.stream.StreamPayloadHandler;
import io.mapsmessaging.network.protocol.impl.stream.StreamWireClient;
import io.mapsmessaging.network.protocol.impl.websockets.Connecting;
import org.eclipse.jetty.http.HttpVersion;

import java.io.IOException;
import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.Base64;
import java.util.Map;

public final class WebSocketStreamClient implements StreamWireClient, HttpResponseListener, WebSocketFrameDecoder.Listener {

  private static final SecureRandom RANDOM = new SecureRandom();
  private final HttpResponseDecoder upgrade;
  private final WebSocketFrameDecoder decoder;
  private final StreamAssembler assembler;
  private final StreamPayloadHandler publisher;
  private final StreamFrameSender sender;
  private final Runnable closeConnection;
  private final String subprotocol;
  private final String expectedAccept;
  private final byte[] request;
  private final byte[] initialMessage;
  private final Packet unusedOutput = new Packet(1, false);
  private boolean ready;
  private boolean closing;

  public WebSocketStreamClient(URI uri, StreamProtocolConfigDTO config, StreamPayloadHandler publisher,
                               StreamFrameSender sender, Runnable closeConnection) throws IOException {
    this.publisher = publisher;
    this.sender = sender;
    this.closeConnection = closeConnection;
    subprotocol = config.getWebSocketSubprotocol();
    if (subprotocol == null || config.getPollInterval() != 0 || !"GET".equalsIgnoreCase(config.getHttpMethod())
        || config.getHttpBody() == null || !config.getHttpBody().isEmpty()) {
      throw new IOException("WebSocket sources use an upgrade GET and do not support HTTP polling or request bodies");
    }
    byte[] nonce = new byte[16];
    RANDOM.nextBytes(nonce);
    String key = Base64.getEncoder().encodeToString(nonce);
    try {
      expectedAccept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
          .digest((key + Connecting.MAGIC_STRING).getBytes(StandardCharsets.US_ASCII)));
    } catch (NoSuchAlgorithmException failure) {
      throw new IOException("Unable to construct WebSocket handshake", failure);
    }
    request = HttpRequestEncoder.webSocket(uri, config.getHttpHeaders(), key, subprotocol);
    initialMessage = config.getInitialRequest().getBytes(StandardCharsets.UTF_8);
    if (initialMessage.length > config.getMaxBufferSize()) {
      throw new IOException("WebSocket initial message exceeds stream payload limit");
    }
    upgrade = new HttpResponseDecoder(this, true, false);
    decoder = new WebSocketFrameDecoder(true, config.getMaxBufferSize());
    // WebSocket messages have boundaries, just like datagrams. AUTO therefore publishes one message.
    assembler = new StreamAssembler(config.getAssemblyType(), config.getMaxBufferSize(), config.getLengthFieldSize(), config.getEndianness(), true);
  }

  @Override
  public byte[] request() {
    return request.clone();
  }

  @Override
  public boolean isReady() {
    return ready;
  }

  @Override
  public boolean isClosing() {
    return closing;
  }

  @Override
  public void receive(Packet packet) throws IOException {
    if (!ready) {
      upgrade.accept(packet.getRawBuffer());
    }
    if (ready && !closing) {
      try {
        decoder.decode(packet, unusedOutput, this);
      } catch (WebSocketProtocolException failure) {
        int code = failure.getCloseCode();
        onClose(new byte[]{(byte) (code >>> 8), (byte) code});
      }
    }
    if (closing) {
      packet.position(packet.limit());
    }
  }

  @Override
  public void onHeaders(HttpVersion version, int status, Map<String, String> headers) throws IOException {
    if (version != HttpVersion.HTTP_1_1 || status != 101 || !hasToken(headers.get("upgrade"), "websocket")
        || !hasToken(headers.get("connection"), "upgrade")
        || !expectedAccept.equals(headers.get("sec-websocket-accept"))
        || headers.containsKey("sec-websocket-extensions")) {
      throw new IOException("Invalid WebSocket upgrade response");
    }
    String selected = headers.get("sec-websocket-protocol");
    if ((subprotocol.isEmpty() && selected != null) || (!subprotocol.isEmpty() && !subprotocol.equals(selected))) {
      throw new IOException("Unexpected WebSocket subprotocol");
    }
    ready = true;
    if (initialMessage.length > 0) {
      sender.send(WebSocketClientFrame.encode(WebSocketFrameDecoder.TEXT, initialMessage), null);
    }
  }

  private static boolean hasToken(String header, String token) {
    return header != null && Arrays.stream(header.split(",")).anyMatch(value -> token.equalsIgnoreCase(value.trim()));
  }

  @Override
  public void onContent(ByteBuffer content) throws IOException {
    throw new IOException("Unexpected HTTP body during WebSocket upgrade");
  }

  @Override
  public void onComplete() throws IOException {
    if (!ready) {
      throw new IOException("WebSocket upgrade did not complete");
    }
  }

  @Override
  public boolean onMessage(byte[] message) throws IOException {
    assembler.accept(ByteBuffer.wrap(message), publisher);
    return true;
  }

  @Override
  public void onPing(byte[] payload) {
    if (!closing) {
      sender.send(WebSocketClientFrame.encode(WebSocketFrameDecoder.PONG, payload), null);
    }
  }

  @Override
  public void onPong(byte[] payload) {
    // No response required.
  }

  @Override
  public void onClose(byte[] payload) {
    if (!closing) {
      closing = true;
      sender.send(WebSocketClientFrame.encode(WebSocketFrameDecoder.CLOSE, payload), closeConnection);
    }
  }
}
