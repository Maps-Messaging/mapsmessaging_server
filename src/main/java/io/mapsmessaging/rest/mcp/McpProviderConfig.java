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

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Independent credentials and resource limits for one active provider. */
public final class McpProviderConfig {

  public static final int MAX_REQUEST_BYTES = 64 * 1024;
  public static final int MAX_RESPONSE_BYTES = 1024 * 1024;
  public static final int MAX_RESULT_CHARS = 256 * 1024;
  public static final int REQUESTS_PER_SECOND = 30;
  public static final int MAX_CONCURRENT_REQUESTS = 2;

  private final byte[] authorization;
  private final int maxRequestBytes;
  private final int maxResponseBytes;
  private final int maxResultChars;
  private final int requestsPerSecond;
  private final int maxConcurrentRequests;

  public McpProviderConfig(String token) {
    this(token, MAX_REQUEST_BYTES, MAX_RESPONSE_BYTES, MAX_RESULT_CHARS, REQUESTS_PER_SECOND, MAX_CONCURRENT_REQUESTS);
  }

  /** Providers can select lower limits without increasing the server's MCP safety ceilings. */
  public McpProviderConfig(String token, int maxRequestBytes, int maxResponseBytes, int maxResultChars, int requestsPerSecond, int maxConcurrentRequests) {
    if (token == null || !token.matches("[A-Za-z0-9._~-]{32,512}")) {
      throw new IllegalArgumentException("MCP token must contain 32 to 512 URL-safe characters");
    }
    this.maxRequestBytes = limit(maxRequestBytes, 1, MAX_REQUEST_BYTES);
    this.maxResponseBytes = limit(maxResponseBytes, 256, MAX_RESPONSE_BYTES);
    this.maxResultChars = limit(maxResultChars, 128, MAX_RESULT_CHARS);
    this.requestsPerSecond = limit(requestsPerSecond, 1, REQUESTS_PER_SECOND);
    this.maxConcurrentRequests = limit(maxConcurrentRequests, 1, MAX_CONCURRENT_REQUESTS);
    authorization = ("Bearer " + token).getBytes(StandardCharsets.UTF_8);
  }

  private static int limit(int value, int min, int max) {
    if (value < min || value > max) {
      throw new IllegalArgumentException("MCP provider limit outside supported range");
    }
    return value;
  }

  boolean authenticates(String supplied) {
    return supplied != null && MessageDigest.isEqual(authorization, supplied.getBytes(StandardCharsets.UTF_8));
  }

  boolean sameCredential(McpProviderConfig other) {
    return MessageDigest.isEqual(authorization, other.authorization);
  }

  int maxRequestBytes() {
    return maxRequestBytes;
  }

  int maxResponseBytes() {
    return maxResponseBytes;
  }

  int maxResultChars() {
    return maxResultChars;
  }

  int requestsPerSecond() {
    return requestsPerSecond;
  }

  int maxConcurrentRequests() {
    return maxConcurrentRequests;
  }
}
