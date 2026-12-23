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

import jakarta.servlet.http.HttpServletRequest;
import jakarta.ws.rs.core.Response;

import java.io.IOException;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import static io.mapsmessaging.rest.api.Constants.URI_PATH;

/**
 * Process-wide registry of active MCP providers on the existing Maps REST listener.
 * Providers own registration lifetime. The manager owns routing and transport limits.
 */
public final class McpManager {

  public static final String REST_PATH = "/api" + URI_PATH + "/mcp";
  private static final McpManager INSTANCE = new McpManager();
  private final Map<String, McpRequestHandler> providers = new ConcurrentHashMap<>();

  private McpManager() {
  }

  public static McpManager getInstance() {
    return INSTANCE;
  }

  public McpRegistration register(String name, McpProviderConfig configuration, McpProvider provider) {
    return register(name, configuration, provider, System::nanoTime);
  }

  synchronized McpRegistration register(String name, McpProviderConfig configuration, McpProvider provider, LongSupplier clock) {
    if (name == null || !name.matches("[a-z][a-z0-9-]{0,63}")) {
      throw new IllegalArgumentException("Invalid MCP provider name");
    }
    Objects.requireNonNull(configuration, "configuration");
    Objects.requireNonNull(provider, "provider");
    if (providers.containsKey(name)) {
      throw new IllegalStateException("MCP provider already registered: " + name);
    }
    for (McpRequestHandler active : providers.values()) {
      if (active.usesCredential(configuration)) {
        throw new IllegalArgumentException("MCP providers must use distinct credentials");
      }
    }
    McpRequestHandler handler = new McpRequestHandler(this, name, configuration, provider, clock);
    providers.put(name, handler);
    return () -> unregister(name, handler);
  }

  private synchronized void unregister(String name, McpRequestHandler handler) {
    providers.remove(name, handler);
  }

  boolean isActive(String name, McpRequestHandler handler) {
    return providers.get(name) == handler;
  }

  Response handle(String name, HttpServletRequest request) throws IOException {
    McpRequestHandler handler = providers.get(name);
    return handler == null ? McpRequestHandler.response(404).build() : handler.handle(request);
  }
}
