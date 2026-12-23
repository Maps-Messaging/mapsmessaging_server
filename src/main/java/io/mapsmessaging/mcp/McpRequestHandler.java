/*
 *
 *  Copyright [ 2026 ] MapsMessaging B.V.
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

package io.mapsmessaging.mcp;

import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** MCP transport validation and limits, using the Maps REST listener. */
final class McpRequestHandler {

  private final McpManager manager;
  private final String name;
  private final McpProviderConfig configuration;
  private final McpProtocol protocol;
  private final LongSupplier clock;
  private final Semaphore concurrent;
  private long windowStart;
  private int requests;

  McpRequestHandler(McpManager manager, String name, McpProviderConfig configuration, McpProvider provider, LongSupplier clock) {
    this.manager = manager;
    this.name = name;
    this.configuration = configuration;
    this.clock = clock;
    protocol = new McpProtocol(provider, configuration.maxResultChars());
    windowStart = clock.getAsLong();
    concurrent = new Semaphore(configuration.maxConcurrentRequests());
  }

  boolean usesCredential(McpProviderConfig other) {
    return configuration.sameCredential(other);
  }

  Response handle(HttpServletRequest request) throws IOException {
    String path = request.getRequestURI();
    boolean legacyTwin = "twin".equals(name) && McpManager.REST_PATH.equals(path);
    if ((!legacyTwin && !(McpManager.REST_PATH + "/" + name).equals(path)) || request.getQueryString() != null) {
      return response(404).build();
    }
    if (!isLocal(request)) {
      return response(403).build();
    }
    String supplied = single(request, "Authorization");
    if (!configuration.authenticates(supplied)) {
      return response(401).header("WWW-Authenticate", "Bearer").build();
    }
    if (!"POST".equals(request.getMethod())) {
      return response(405).header("Allow", "POST").build();
    }
    if (!allowRequest() || !concurrent.tryAcquire()) {
      return response(429).header("Retry-After", "1").build();
    }
    try {
      return process(request);
    } finally {
      concurrent.release();
    }
  }

  private Response process(HttpServletRequest request) throws IOException {
    String version = single(request, "MCP-Protocol-Version");
    if (request.getHeader("MCP-Protocol-Version") != null && (version == null || !McpProtocol.VERSIONS.contains(version))) {
      return response(400).build();
    }
    String contentType = single(request, "Content-Type");
    if (contentType == null || !contentType.split(";", 2)[0].trim().equalsIgnoreCase("application/json")) {
      return response(415).build();
    }
    String accept = String.join(",", headers(request, "Accept"));
    if (!accepts(accept, "application/json") || !accepts(accept, "text/event-stream")) {
      return response(406).build();
    }
    if (request.getContentLengthLong() > configuration.maxRequestBytes()) {
      return response(413).build();
    }
    byte[] body = request.getInputStream().readNBytes(configuration.maxRequestBytes() + 1);
    if (body.length > configuration.maxRequestBytes()) {
      return response(413).build();
    }
    String payload;
    try {
      payload = StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(body)).toString();
    } catch (CharacterCodingException exception) {
      return response(400).build();
    }
    if (!manager.isActive(name, this)) {
      return response(404).build();
    }
    JsonObject result = protocol.handle(payload);
    if (!manager.isActive(name, this)) {
      return response(404).build();
    }
    if (result == null) {
      return response(202).build();
    }
    byte[] bytes = result.toString().getBytes(StandardCharsets.UTF_8);
    if (bytes.length > configuration.maxResponseBytes()) {
      bytes = McpProtocol.error(result.get("id"), -32000, "Response exceeds MCP size limit").toString().getBytes(StandardCharsets.UTF_8);
      if (bytes.length > configuration.maxResponseBytes()) {
        bytes = McpProtocol.error(JsonNull.INSTANCE, -32000, "Response exceeds MCP size limit").toString().getBytes(StandardCharsets.UTF_8);
      }
    }
    return response(200).type("application/json; charset=utf-8").entity(new McpResponseBody(bytes)).build();
  }

  private static boolean isLocal(HttpServletRequest request) {
    // Both ends must be IPv4 loopback even when the Maps REST listener binds to all interfaces.
    if (!"127.0.0.1".equals(request.getRemoteAddr()) || !"127.0.0.1".equals(request.getLocalAddr())) {
      return false;
    }
    for (String name : List.of("Origin", "Forwarded", "X-Forwarded-For", "X-Forwarded-Host", "X-Forwarded-Proto", "X-Real-IP")) {
      if (request.getHeader(name) != null) {
        return false;
      }
    }
    String host = single(request, "Host");
    String localPort = ":" + request.getLocalPort();
    if (("127.0.0.1" + localPort).equals(host) || ("localhost" + localPort).equalsIgnoreCase(host)) {
      return true;
    }
    int defaultPort = request.isSecure() ? 443 : 80;
    return request.getLocalPort() == defaultPort && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host));
  }

  private synchronized boolean allowRequest() {
    long now = clock.getAsLong();
    if (now - windowStart >= TimeUnit.SECONDS.toNanos(1)) {
      windowStart = now;
      requests = 0;
    }
    if (requests >= configuration.requestsPerSecond()) {
      return false;
    }
    requests++;
    return true;
  }

  private static boolean accepts(String header, String required) {
    if (header == null) {
      return false;
    }
    for (String value : header.toLowerCase(Locale.ROOT).split(",")) {
      String[] parts = value.split(";");
      if (required.equals(parts[0].trim())) {
        double quality = 1.0;
        for (int index = 1; index < parts.length; index++) {
          String parameter = parts[index].trim();
          if (parameter.startsWith("q=")) {
            try {
              quality = Double.parseDouble(parameter.substring(2));
            } catch (NumberFormatException exception) {
              quality = 0;
            }
          }
        }
        if (quality > 0 && quality <= 1) {
          return true;
        }
      }
    }
    return false;
  }

  private static List<String> headers(HttpServletRequest request, String name) {
    Enumeration<String> values = request.getHeaders(name);
    return values == null ? List.of() : Collections.list(values);
  }

  private static String single(HttpServletRequest request, String name) {
    List<String> values = headers(request, name);
    return values.size() == 1 ? values.getFirst() : null;
  }

  static Response.ResponseBuilder response(int status) {
    return Response.status(status).header("Cache-Control", "no-store");
  }
}
