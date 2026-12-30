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

import io.mapsmessaging.network.StreamSourceAddress;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** Serializes a bounded HTTP/1.1 request without owning a socket or a client thread. */
public final class HttpRequestEncoder {

  public static final int MAX_HEADER_BYTES = 32768;
  private static final String TOKEN = "[!#$%&'*+.^_\u0060|~0-9A-Za-z-]+";
  private static final Set<String> RESERVED = Set.of("host", "connection", "content-length", "transfer-encoding",
      "upgrade", "accept-encoding", "expect", "sec-websocket-key", "sec-websocket-version",
      "sec-websocket-extensions", "sec-websocket-protocol");

  private HttpRequestEncoder() {}

  public static byte[] request(URI uri, String method, Map<String, String> additionalHeaders, byte[] body) throws IOException {
    if (method == null || !method.matches(TOKEN) || "CONNECT".equalsIgnoreCase(method) || "TRACE".equalsIgnoreCase(method)) {
      throw new IOException("Unsupported HTTP method");
    }
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Connection", "close");
    headers.put("Accept-Encoding", "identity");
    headers.put("Content-Length", Integer.toString(body.length));
    return encode(uri, method, headers, additionalHeaders, body);
  }

  public static byte[] webSocket(URI uri, Map<String, String> additionalHeaders, String key, String subprotocol) throws IOException {
    Map<String, String> headers = new LinkedHashMap<>();
    headers.put("Connection", "Upgrade");
    headers.put("Upgrade", "websocket");
    headers.put("Sec-WebSocket-Version", "13");
    headers.put("Sec-WebSocket-Key", key);
    if (!subprotocol.isEmpty()) {
      if (!subprotocol.matches(TOKEN)) {
        throw new IOException("Invalid WebSocket subprotocol");
      }
      headers.put("Sec-WebSocket-Protocol", subprotocol);
    }
    return encode(uri, "GET", headers, additionalHeaders, new byte[0]);
  }

  private static byte[] encode(URI uri, String method, Map<String, String> headers, Map<String, String> additionalHeaders, byte[] body) throws IOException {
    if (additionalHeaders == null) {
      throw new IOException("HTTP headers must not be null");
    }
    StringBuilder request = new StringBuilder(method).append(' ').append(StreamSourceAddress.requestTarget(uri))
        .append(" HTTP/1.1\r\nHost: ").append(uri.getRawAuthority()).append("\r\n");
    for (Map.Entry<String, String> entry : headers.entrySet()) {
      appendHeader(request, entry.getKey(), entry.getValue());
    }
    for (Map.Entry<String, String> entry : additionalHeaders.entrySet()) {
      String name = entry.getKey();
      if (name == null || RESERVED.contains(name.toLowerCase(Locale.ROOT))) {
        throw new IOException("HTTP header is managed by the wire protocol: " + name);
      }
      appendHeader(request, name, entry.getValue());
    }
    request.append("\r\n");
    if (request.length() > MAX_HEADER_BYTES) {
      throw new IOException("HTTP request headers exceed configured limit");
    }
    byte[] header = request.toString().getBytes(StandardCharsets.ISO_8859_1);
    if (body.length > Integer.MAX_VALUE - header.length) {
      throw new IOException("HTTP request exceeds supported size");
    }
    byte[] result = new byte[header.length + body.length];
    System.arraycopy(header, 0, result, 0, header.length);
    System.arraycopy(body, 0, result, header.length, body.length);
    return result;
  }

  private static void appendHeader(StringBuilder request, String name, String value) throws IOException {
    if (name == null || !name.matches(TOKEN) || value == null) {
      throw new IOException("Invalid HTTP header");
    }
    for (int i = 0; i < value.length(); i++) {
      char c = value.charAt(i);
      if ((c < 32 && c != '\t') || c == 127 || c > 255) {
        throw new IOException("Invalid HTTP header value");
      }
    }
    if ((long) request.length() + name.length() + value.length() + 4 > MAX_HEADER_BYTES) {
      throw new IOException("HTTP request headers exceed configured limit");
    }
    request.append(name).append(": ").append(value).append("\r\n");
  }
}
