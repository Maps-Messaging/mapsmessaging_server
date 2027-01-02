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

import java.nio.ByteBuffer;
import java.util.Arrays;

/** MAPS datagram header in network byte order. Network IDs filter traffic but do not authenticate it. */
record LoRaPacket(int networkId, int source, int destination, byte[] payload) {
  static final int HEADER = 4;
  static final int TRAILER = 2;
  static final int MTU = 255;
  static final int OVERHEAD = HEADER + TRAILER;
  static final int BROADCAST = 255;

  LoRaPacket {
    if (!valid(networkId, source, destination) || payload == null || payload.length == 0 || payload.length > MTU - OVERHEAD) {
      throw new IllegalArgumentException("Invalid MAPS LoRa datagram");
    }
    payload = payload.clone();
  }

  private static boolean valid(int networkId, int source, int destination) {
    return networkId >= 0 && networkId <= 0xffff && source > 0 && source < BROADCAST && destination > 0 && destination <= BROADCAST;
  }

  static LoRaPacket decode(byte[] frame) {
    return parse(frame).packet();
  }

  enum Rejection { MALFORMED, CRC }

  record Result(LoRaPacket packet, Rejection rejection) {
  }

  static Result parse(byte[] frame) {
    if (frame == null || frame.length <= OVERHEAD || frame.length > MTU) {
      return new Result(null, Rejection.MALFORMED);
    }
    ByteBuffer input = ByteBuffer.wrap(frame);
    int end = frame.length - TRAILER;
    if (input.getShort(end) != crc(frame, end)) {
      return new Result(null, Rejection.CRC);
    }
    int network = Short.toUnsignedInt(input.getShort());
    int sender = Byte.toUnsignedInt(input.get());
    int target = Byte.toUnsignedInt(input.get());
    if (!valid(network, sender, target)) {
      return new Result(null, Rejection.MALFORMED);
    }
    return new Result(new LoRaPacket(network, sender, target, Arrays.copyOfRange(frame, HEADER, end)), null);
  }

  boolean matches(int network, int node) {
    return networkId == network && source != node && (destination == node || destination == BROADCAST);
  }

  @Override
  public byte[] payload() {
    return payload.clone();
  }

  byte[] encode() {
    ByteBuffer frame = ByteBuffer.allocate(HEADER + payload.length + TRAILER);
    frame.putShort((short) networkId).put((byte) source).put((byte) destination).put(payload);
    frame.putShort(crc(frame.array(), frame.position()));
    return frame.array();
  }

  // CRC-16/CCITT-FALSE, polynomial 0x1021, initial 0xffff, no reflection or final XOR.
  private static short crc(byte[] bytes, int length) {
    int value = 0xffff;
    for (int index = 0; index < length; index++) {
      value ^= Byte.toUnsignedInt(bytes[index]) << 8;
      for (int bit = 0; bit < 8; bit++) {
        value = (value & 0x8000) == 0 ? value << 1 : (value << 1) ^ 0x1021;
      }
    }
    return (short) value;
  }
}
