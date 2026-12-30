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
import static org.junit.jupiter.api.Assertions.assertTrue;

class NetworkStreamManagerInitialDelayTest {

  @Test
  void defaultDelayIsRandomWithinConfiguredRange() {
    for (int i = 0; i < 100; i++) {
      long delay = NetworkStreamManager.resolveInitialDelay(-1);
      assertTrue(delay >= 10000 && delay <= 30000);
    }
  }

  @Test
  void explicitDelayIsPreserved() {
    assertEquals(0, NetworkStreamManager.resolveInitialDelay(0));
    assertEquals(12345, NetworkStreamManager.resolveInitialDelay(12345));
    assertThrows(IllegalArgumentException.class, () -> NetworkStreamManager.resolveInitialDelay(-2));
  }
}
