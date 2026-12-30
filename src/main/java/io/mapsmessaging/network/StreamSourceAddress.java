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

package io.mapsmessaging.network;

import java.net.URI;
import java.util.Locale;

/** Maps web source URLs to existing outbound endpoint schemes without altering the HTTP request target. */
public final class StreamSourceAddress {

  private StreamSourceAddress() {}

  public static boolean isHttp(String url) {
    return hasScheme(url, "http") || hasScheme(url, "https");
  }

  public static boolean isWebSocket(String url) {
    return hasScheme(url, "ws") || hasScheme(url, "wss");
  }

  private static boolean hasScheme(String url, String scheme) {
    return url != null && url.regionMatches(true, 0, scheme + "://", 0, scheme.length() + 3);
  }

  public static URI webUri(String url) {
    URI uri = URI.create(url);
    if ((!isHttp(url) && !isWebSocket(url)) || uri.getHost() == null || uri.getRawUserInfo() != null
        || uri.getRawFragment() != null || uri.getPort() == 0 || uri.getPort() > 65535) {
      throw new IllegalArgumentException("Invalid web stream URL");
    }
    return URI.create(uri.toASCIIString());
  }

  public static String transportUrl(String url) {
    if (!isHttp(url) && !isWebSocket(url)) {
      return url;
    }
    URI uri = webUri(url);
    String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
    boolean secure = "https".equals(scheme) || "wss".equals(scheme);
    int port = uri.getPort() == -1 ? (secure ? 443 : 80) : uri.getPort();
    String host = uri.getHost();
    if (host.contains(":") && !host.startsWith("[")) {
      host = "[" + host + "]";
    }
    return (secure ? "ssl://" : "tcp://") + host + ":" + port + "/";
  }

  public static String requestTarget(URI uri) {
    String path = uri.getRawPath();
    if (path == null || path.isEmpty()) {
      path = "/";
    }
    return uri.getRawQuery() == null ? path : path + "?" + uri.getRawQuery();
  }
}
