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

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonParseException;
import com.google.gson.JsonParser;
import com.google.gson.Strictness;
import com.google.gson.stream.JsonReader;
import com.google.gson.stream.JsonToken;

import java.io.IOException;
import java.io.StringReader;
import java.util.Objects;
import java.util.Set;

/** Stateless, JSON-only MCP requests; no sessions or server notifications. */
public final class McpProtocol {

  public static final String VERSION = "2025-11-25";
  public static final Set<String> VERSIONS = Set.of("2025-06-18", VERSION);
  private final McpToolSet tools;
  private final String serverName;
  private final String serverVersion;
  private final String instructions;

  public McpProtocol(McpProvider provider) {
    this(provider, McpProviderConfig.MAX_RESULT_CHARS);
  }

  McpProtocol(McpProvider provider, int maxResultChars) {
    serverName = Objects.requireNonNull(provider.serverName(), "serverName");
    serverVersion = Objects.requireNonNull(provider.serverVersion(), "serverVersion");
    instructions = Objects.requireNonNull(provider.instructions(), "instructions");
    tools = new McpToolSet(provider, maxResultChars);
  }

  public JsonObject handle(String body) {
    if (body.isBlank()) {
      return error(JsonNull.INSTANCE, -32700, "Parse error");
    }
    JsonElement value;
    try {
      JsonReader reader = new JsonReader(new StringReader(body));
      reader.setStrictness(Strictness.STRICT);
      value = JsonParser.parseReader(reader);
      if (reader.peek() != JsonToken.END_DOCUMENT) {
        return error(JsonNull.INSTANCE, -32700, "Parse error");
      }
    } catch (JsonParseException | IOException exception) {
      return error(JsonNull.INSTANCE, -32700, "Parse error");
    }
    if (!value.isJsonObject()) {
      return error(JsonNull.INSTANCE, -32600, "Invalid request");
    }
    JsonObject request = value.getAsJsonObject();
    JsonElement id = request.get("id");
    boolean notification = id == null;
    if (!notification && (!id.isJsonPrimitive() || (!id.getAsJsonPrimitive().isNumber() && !id.getAsJsonPrimitive().isString()))) {
      return error(JsonNull.INSTANCE, -32600, "Invalid request ID");
    }
    String method = string(request, "method");
    if (!"2.0".equals(string(request, "jsonrpc")) || method == null || method.isBlank()) {
      return error(notification ? JsonNull.INSTANCE : id, -32600, "Invalid request");
    }
    if (notification) {
      return null;
    }
    JsonElement supplied = request.get("params");
    if (supplied != null && !supplied.isJsonObject()) {
      return error(id, -32602, "Expected object parameters");
    }
    JsonObject params = supplied == null ? new JsonObject() : supplied.getAsJsonObject();
    return switch (method) {
      case "initialize" -> initialize(id, params);
      case "ping" -> success(id, new JsonObject());
      case "tools/list" -> params.has("cursor") ? error(id, -32602, "No additional tool pages") : success(id, tools.list());
      case "tools/call" -> call(id, params);
      default -> error(id, -32601, "Method not found");
    };
  }

  private JsonObject initialize(JsonElement id, JsonObject params) {
    String requested = string(params, "protocolVersion");
    if (requested == null || !object(params, "capabilities") || !object(params, "clientInfo")) {
      return error(id, -32602, "Invalid initialize parameters");
    }
    JsonObject result = new JsonObject();
    result.addProperty("protocolVersion", VERSIONS.contains(requested) ? requested : VERSION);
    JsonObject capabilities = new JsonObject();
    JsonObject toolCapability = new JsonObject();
    toolCapability.addProperty("listChanged", false);
    capabilities.add("tools", toolCapability);
    result.add("capabilities", capabilities);
    JsonObject info = new JsonObject();
    info.addProperty("name", serverName);
    info.addProperty("version", serverVersion);
    result.add("serverInfo", info);
    result.addProperty("instructions", instructions);
    return success(id, result);
  }

  private JsonObject call(JsonElement id, JsonObject params) {
    String name = string(params, "name");
    if (!tools.contains(name)) {
      return error(id, -32602, "Unknown tool");
    }
    JsonElement arguments = params.get("arguments");
    if (arguments != null && !arguments.isJsonObject()) {
      return error(id, -32602, "Expected object arguments");
    }
    return success(id, tools.call(name, arguments == null ? new JsonObject() : arguments.getAsJsonObject()));
  }

  public static String string(JsonObject object, String name) {
    JsonElement field = object.get(name);
    return field != null && field.isJsonPrimitive() && field.getAsJsonPrimitive().isString() ? field.getAsString() : null;
  }

  private static boolean object(JsonObject value, String key) {
    return value.has(key) && value.get(key).isJsonObject();
  }

  private static JsonObject success(JsonElement id, JsonObject result) {
    JsonObject response = envelope(id);
    response.add("result", result);
    return response;
  }

  static JsonObject error(JsonElement id, int code, String message) {
    JsonObject response = envelope(id);
    JsonObject error = new JsonObject();
    error.addProperty("code", code);
    error.addProperty("message", message);
    response.add("error", error);
    return response;
  }

  private static JsonObject envelope(JsonElement id) {
    JsonObject response = new JsonObject();
    response.addProperty("jsonrpc", "2.0");
    response.add("id", id);
    return response;
  }
}
