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

import java.util.List;

/**
 * A trusted in-process provider contributes a fixed set of tools to a named MCP endpoint.
 * Providers must enforce resource and operation permissions themselves; registration and
 * MCP tool annotations are not authorisation for Maps management operations.
 */
public interface McpProvider {

  String serverName();

  String serverVersion();

  String instructions();

  List<McpTool> tools();

  default String operationFailureMessage() {
    return "MCP operation failed";
  }
}
