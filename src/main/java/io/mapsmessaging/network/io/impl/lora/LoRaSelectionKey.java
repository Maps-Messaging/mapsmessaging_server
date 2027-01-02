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

package io.mapsmessaging.network.io.impl.lora;

import java.nio.channels.SelectableChannel;

import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.Queue;

/** Serial callbacks signal readiness without a selectable channel. SelectorTask clears write interest after draining its queue. */
final class LoRaSelectionKey extends SelectionKey {

  private final Queue<LoRaPacket> incoming;
  private volatile boolean valid = true;
  private volatile int interests;

  LoRaSelectionKey(Queue<LoRaPacket> incoming) {
    this.incoming = incoming;
  }

  @Override
  public SelectableChannel channel() {
    return null;
  }

  @Override
  public Selector selector() {
    return null;
  }

  @Override
  public boolean isValid() {
    return valid;
  }

  @Override
  public void cancel() {
    valid = false;
  }

  @Override
  public int interestOps() {
    return interests;
  }

  @Override
  public SelectionKey interestOps(int ops) {
    interests = ops;
    return this;
  }

  @Override
  public int readyOps() {
    return interests & (incoming.isEmpty() ? OP_WRITE : OP_READ | OP_WRITE);
  }
}
