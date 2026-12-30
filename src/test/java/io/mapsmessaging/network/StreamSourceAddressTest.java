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

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class StreamSourceAddressTest {

  @Test
  void webUrlsUseExistingTransportsAndDefaultPorts() {
    assertEquals("tcp://example.org:80/", StreamSourceAddress.transportUrl("http://example.org/api"));
    assertEquals("ssl://example.org:443/", StreamSourceAddress.transportUrl("https://example.org/api"));
    assertEquals("tcp://example.org:9000/", StreamSourceAddress.transportUrl("ws://example.org:9000/feed"));
    assertEquals("ssl://example.org:443/", StreamSourceAddress.transportUrl("wss://example.org/feed"));
    assertEquals("ssl://[::1]:8443/", StreamSourceAddress.transportUrl("wss://[::1]:8443/feed"));
    assertEquals("tcp://example.org:1234", StreamSourceAddress.transportUrl("tcp://example.org:1234"));
  }

  @Test
  void rawRequestTargetAndQueryArePreserved() {
    assertEquals("/api/a%2Fb?x=one%20two&x=3",
        StreamSourceAddress.requestTarget(StreamSourceAddress.webUri("https://example.org/api/a%2Fb?x=one%20two&x=3")));
    assertEquals("/?x=1", StreamSourceAddress.requestTarget(StreamSourceAddress.webUri("https://example.org?x=1")));
    assertThrows(IllegalArgumentException.class, () -> StreamSourceAddress.webUri("https://example.org/path#fragment"));
    assertThrows(IllegalArgumentException.class, () -> StreamSourceAddress.webUri("https://user@example.org/path"));
  }
}
