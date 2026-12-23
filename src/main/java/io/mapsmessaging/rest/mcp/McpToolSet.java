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

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.Strictness;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Fixed tool catalogue and common MCP tool result encoding for trusted in-process use. */
public final class McpToolSet {

  private static final Gson JSON = new GsonBuilder().serializeNulls().setStrictness(Strictness.STRICT).create();
  private final Map<String, McpTool> tools;
  private final int maxResultChars;
  private final String failureMessage;

  public McpToolSet(McpProvider provider) {
    this(provider, McpProviderConfig.MAX_RESULT_CHARS);
  }

  McpToolSet(McpProvider provider, int maxResultChars) {
    Map<String, McpTool> indexed = new LinkedHashMap<>();
    for (McpTool tool : List.copyOf(provider.tools())) {
      if (indexed.putIfAbsent(tool.name(), tool) != null) {
        throw new IllegalArgumentException("Duplicate MCP tool name: " + tool.name());
      }
    }
    tools = Collections.unmodifiableMap(indexed);
    this.maxResultChars = maxResultChars;
    failureMessage = Objects.requireNonNull(provider.operationFailureMessage(), "failureMessage");
  }

  public boolean contains(String name) {
    return name != null && tools.containsKey(name);
  }

  public JsonObject list() {
    JsonArray descriptions = new JsonArray();
    tools.values().forEach(tool -> descriptions.add(tool.definition()));
    JsonObject result = new JsonObject();
    result.add("tools", descriptions);
    return result;
  }

  public JsonObject call(String name, JsonObject arguments) {
    try {
      McpTool tool = tools.get(name);
      if (tool == null) {
        throw new McpToolException("Unknown tool");
      }
      JsonObject data = tool.execute(arguments);
      String encoded = JSON.toJson(data);
      if (encoded.length() > maxResultChars) {
        throw new McpToolException("Result exceeds MCP size limit");
      }
      return result(data, encoded, false);
    } catch (McpToolException exception) {
      return failure(exception.getMessage());
    } catch (RuntimeException exception) {
      return failure(failureMessage);
    }
  }

  private JsonObject failure(String message) {
    JsonObject data = new JsonObject();
    data.addProperty("message", message);
    String encoded = JSON.toJson(data);
    if (encoded.length() > maxResultChars) {
      data.addProperty("message", "MCP operation failed");
      encoded = JSON.toJson(data);
    }
    return result(data, encoded, true);
  }

  private static JsonObject result(JsonObject data, String encoded, boolean error) {
    JsonObject result = new JsonObject();
    JsonArray content = new JsonArray();
    JsonObject text = new JsonObject();
    text.addProperty("type", "text");
    text.addProperty("text", encoded);
    content.add(text);
    result.add("content", content);
    result.add("structuredContent", data);
    result.addProperty("isError", error);
    return result;
  }
}
