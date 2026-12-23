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

import java.util.Objects;
import java.util.function.Function;

/** A tool description and its trusted provider-owned execution function. */
public final class McpTool {

  private final String name;
  private final JsonObject definition;
  private final Function<JsonObject, JsonObject> operation;

  public McpTool(JsonObject definition, Function<JsonObject, JsonObject> operation) {
    this.definition = Objects.requireNonNull(definition, "definition").deepCopy();
    name = McpProtocol.string(this.definition, "name");
    if (name == null || name.isBlank() || !this.definition.has("inputSchema") ||
        !this.definition.get("inputSchema").isJsonObject()) {
      throw new IllegalArgumentException("Invalid MCP tool definition");
    }
    this.operation = Objects.requireNonNull(operation, "operation");
  }

  public String name() {
    return name;
  }

  public JsonObject definition() {
    return definition.deepCopy();
  }

  JsonObject execute(JsonObject arguments) {
    return Objects.requireNonNull(operation.apply(arguments), "MCP tool result");
  }
}
