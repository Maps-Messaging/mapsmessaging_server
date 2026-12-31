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

package io.mapsmessaging.rest.mcp;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class McpManagerTest {

  private static final String PING = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"ping\"}";
  private static final String LIST = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";
  private static final String INITIALIZE = """
      {"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-11-25","capabilities":{},"clientInfo":{}}}
      """;
  private final McpManager manager = McpManager.getInstance();

  @Test
  void distinctProvidersIsolateToolsAndServerMetadata() throws IOException {
    try (McpRegistration first = manager.register("alpha", new McpProviderConfig(), provider("alpha", List.of(tool("alpha_read", args -> new JsonObject()))));
         McpRegistration second = manager.register("beta", new McpProviderConfig(), provider("beta", List.of(tool("beta_read", args -> new JsonObject()))))) {
      assertEquals("alpha_read", result(post("alpha", LIST)).getAsJsonArray("tools").get(0).getAsJsonObject().get("name").getAsString());
      assertEquals("beta_read", result(post("beta", LIST)).getAsJsonArray("tools").get(0).getAsJsonObject().get("name").getAsString());
      assertEquals("alpha", result(post("alpha", INITIALIZE)).getAsJsonObject("serverInfo").get("name").getAsString());
      assertEquals("beta", result(post("beta", INITIALIZE)).getAsJsonObject("serverInfo").get("name").getAsString());
      assertEquals(-32602, body(post("alpha", call("beta_read"))).getAsJsonObject("error").get("code").getAsInt());
      assertEquals(404, post("missing", LIST).getStatus());
    }
  }

  @Test
  void namesLimitsAndToolDefinitionsAreValidatedBeforeRegistration() throws IOException {
    McpProvider provider = provider("alpha", List.of(tool("read", args -> new JsonObject())));
    assertThrows(IllegalArgumentException.class, () -> manager.register("../alpha", new McpProviderConfig(), provider));
    assertThrows(IllegalArgumentException.class, () -> new McpProviderConfig(0, 1024, 256, 1, 1));
    try (McpRegistration registration = manager.register("alpha", new McpProviderConfig(), provider)) {
      assertThrows(IllegalStateException.class, () -> manager.register("alpha", new McpProviderConfig(), provider));
      assertThrows(IllegalArgumentException.class, () -> manager.register("beta", new McpProviderConfig(),
          provider("beta", List.of(tool("duplicate", args -> new JsonObject()), tool("duplicate", args -> new JsonObject())))));
      assertEquals(404, post("beta", PING).getStatus());
      assertEquals(200, post("alpha", PING).getStatus());
    }
  }

  @Test
  void closingOneRegistrationCannotAffectAnotherOrItsReplacement() throws IOException {
    McpProvider provider = provider("alpha", List.of());
    try (McpRegistration first = manager.register("alpha", new McpProviderConfig(), provider);
         McpRegistration second = manager.register("beta", new McpProviderConfig(), provider("beta", List.of()))) {
      first.close();
      assertEquals(404, post("alpha", PING).getStatus());
      assertEquals(200, post("beta", PING).getStatus());
      try (McpRegistration replacement = manager.register("alpha", new McpProviderConfig(), provider)) {
        first.close();
        assertEquals(200, post("alpha", PING).getStatus());
      }
      assertEquals(200, post("beta", PING).getStatus());
    }
  }

  @Test
  void nonLoopbackPeerAndInterfaceAreAccepted() throws IOException {
    try (McpRegistration registration = manager.register("alpha", new McpProviderConfig(), provider("alpha", List.of()))) {
      HttpServletRequest ipv4 = request(McpManager.REST_PATH + "/alpha", INITIALIZE);
      when(ipv4.getRemoteAddr()).thenReturn("192.0.2.10");
      when(ipv4.getLocalAddr()).thenReturn("192.0.2.20");
      assertEquals("alpha", result(manager.handle("alpha", ipv4)).getAsJsonObject("serverInfo").get("name").getAsString());

      HttpServletRequest ipv6 = request(McpManager.REST_PATH + "/alpha", INITIALIZE);
      when(ipv6.getRemoteAddr()).thenReturn("2001:db8::10");
      when(ipv6.getLocalAddr()).thenReturn("2001:db8::20");
      assertEquals("alpha", result(manager.handle("alpha", ipv6)).getAsJsonObject("serverInfo").get("name").getAsString());
    }
  }

  @Test
  void requestLimitsAreIndependentAndProviderNameIsRequired() throws IOException {
    AtomicLong clock = new AtomicLong();
    McpProviderConfig limited = new McpProviderConfig(128, 1024, 256, 1, 1);
    try (McpRegistration first = manager.register("twin", limited, provider("twin", List.of()), clock::get);
         McpRegistration second = manager.register("beta", new McpProviderConfig(), provider("beta", List.of()), clock::get)) {
      assertEquals(200, post("twin", PING).getStatus());
      assertEquals(429, post("twin", PING).getStatus());
      assertEquals(404, manager.handle("twin", request(McpManager.REST_PATH, PING)).getStatus());
      assertEquals(200, post("beta", PING).getStatus());
      assertEquals(404, manager.handle("beta", request(McpManager.REST_PATH, PING)).getStatus());
      clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
      assertEquals(413, post("twin", " ".repeat(129)).getStatus());
      assertEquals(200, post("beta", PING).getStatus());
    }
  }

  @Test
  void defaultRateLimitResetsAtNextWindowWithoutSleeps() throws IOException {
    AtomicLong clock = new AtomicLong();
    try (McpRegistration registration = manager.register("alpha", new McpProviderConfig(), provider("alpha", List.of()), clock::get)) {
      for (int index = 0; index < McpProviderConfig.REQUESTS_PER_SECOND; index++) {
        assertEquals(200, post("alpha", PING).getStatus());
      }
      Response blocked = post("alpha", PING);
      assertEquals(429, blocked.getStatus());
      assertEquals("1", blocked.getHeaderString("Retry-After"));
      clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
      assertEquals(200, post("alpha", PING).getStatus());
    }
  }

  @Test
  void toolSetSnapshotsDefinitionsAndSanitisesFailures() {
    McpTool read = tool("read", args -> {
      throw new IllegalStateException("private details");
    });
    read.definition().addProperty("name", "changed");
    McpToolSet tools = new McpToolSet(provider("alpha", List.of(read, tool("large", args -> {
      JsonObject data = new JsonObject();
      data.addProperty("value", "a".repeat(McpProviderConfig.MAX_RESULT_CHARS));
      return data;
    }))));
    assertTrue(tools.contains("read"));
    assertFalse(tools.contains("changed"));
    assertEquals("read", tools.list().getAsJsonArray("tools").get(0).getAsJsonObject().get("name").getAsString());
    JsonObject failed = tools.call("read", new JsonObject());
    assertTrue(failed.get("isError").getAsBoolean());
    assertFalse(failed.toString().contains("private details"));
    assertTrue(tools.call("large", new JsonObject()).get("isError").getAsBoolean());
  }

  private Response post(String name, String payload) throws IOException {
    return manager.handle(name, request(McpManager.REST_PATH + "/" + name, payload));
  }

  private static HttpServletRequest request(String path, String payload) throws IOException {
    HttpServletRequest request = mock(HttpServletRequest.class);
    when(request.getRequestURI()).thenReturn(path);
    when(request.getMethod()).thenReturn("POST");
    when(request.getRemoteAddr()).thenReturn("127.0.0.1");
    when(request.getLocalAddr()).thenReturn("127.0.0.1");
    when(request.getLocalPort()).thenReturn(8080);
    Map<String, String> headers = Map.of("Host", "127.0.0.1:8080", "Content-Type", "application/json",
        "Accept", "application/json, text/event-stream");
    when(request.getHeaders(org.mockito.ArgumentMatchers.anyString())).thenAnswer(invocation -> {
      String value = headers.get(invocation.getArgument(0));
      return Collections.enumeration(value == null ? List.of() : List.of(value));
    });
    when(request.getHeader(org.mockito.ArgumentMatchers.anyString())).thenAnswer(invocation -> headers.get(invocation.getArgument(0)));
    byte[] bytes = payload.getBytes(StandardCharsets.UTF_8);
    when(request.getContentLengthLong()).thenReturn((long) bytes.length);
    ServletInputStream stream = mock(ServletInputStream.class);
    when(stream.readNBytes(anyInt())).thenReturn(bytes);
    when(request.getInputStream()).thenReturn(stream);
    return request;
  }

  private static JsonObject body(Response response) throws IOException {
    assertEquals(200, response.getStatus());
    ByteArrayOutputStream output = new ByteArrayOutputStream();
    ((McpResponseBody) response.getEntity()).writeTo(output);
    return JsonParser.parseString(output.toString(StandardCharsets.UTF_8)).getAsJsonObject();
  }

  private static JsonObject result(Response response) throws IOException {
    return body(response).getAsJsonObject("result");
  }

  private static String call(String name) {
    return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"" + name + "\"}}";
  }

  private static McpTool tool(String name, Function<JsonObject, JsonObject> operation) {
    JsonObject definition = new JsonObject();
    definition.addProperty("name", name);
    JsonObject schema = new JsonObject();
    schema.addProperty("type", "object");
    definition.add("inputSchema", schema);
    return new McpTool(definition, operation);
  }

  private static McpProvider provider(String name, List<McpTool> tools) {
    return new McpProvider() {
      @Override
      public String serverName() {
        return name;
      }

      @Override
      public String serverVersion() {
        return "1";
      }

      @Override
      public String instructions() {
        return "Read-only test provider";
      }

      @Override
      public List<McpTool> tools() {
        return tools;
      }
    };
  }
}
