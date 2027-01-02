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

import io.mapsmessaging.network.io.impl.NetworkInfoHelper;
import org.junit.jupiter.api.Test;

import java.net.SocketException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static org.junit.jupiter.api.Assertions.*;

class LoRaPacketTest {
  @Test
  void packet_owns_its_bytes_without_consuming_the_source_buffer() {
    ByteBuffer source = ByteBuffer.wrap(new byte[] {0, 1, 2, 3});
    source.position(1);
    LoRaPacket packet = LoRaPacket.fromBuffer(42, 2, 7, source);
    assertEquals(1, source.position());
    source.put(1, (byte) 5);
    byte[] frame = packet.encode();
    LoRaPacket decoded = LoRaPacket.decode(frame);
    frame[LoRaPacket.HEADER] = 6;
    decoded.payload()[0] = 7;
    ByteBuffer destination = ByteBuffer.allocate(decoded.payloadLength());
    decoded.writePayload(destination);
    assertArrayEquals(new byte[] {1, 2, 3}, destination.array());
  }

  @Test
  void standard_crc_check_vector_covers_header_and_payload() {
    LoRaPacket packet = new LoRaPacket(0x3132, 0x33, 0x34, "56789".getBytes(StandardCharsets.US_ASCII));
    byte[] bytes = packet.encode();
    assertArrayEquals(new byte[] {'1','2','3','4','5','6','7','8','9',0x29,(byte) 0xb1}, bytes);
    assertArrayEquals(packet.payload(), LoRaPacket.decode(bytes).payload());
    for (int bit = 0; bit < bytes.length * 8; bit++) {
      byte[] corrupt = bytes.clone();
      corrupt[bit / 8] ^= (byte) (1 << (bit % 8));
      assertNull(LoRaPacket.decode(corrupt));
    }
    for (int length = 0; length < bytes.length; length++) {
      assertNull(LoRaPacket.decode(Arrays.copyOf(bytes, length)));
    }
  }

  @Test
  void enforces_address_and_payload_limits() throws SocketException {
    LoRaInterfaceInformation info = new LoRaInterfaceInformation(LoRaPacket.MTU, null);
    assertNull(info.getBroadcast());
    assertEquals(249, NetworkInfoHelper.getMTU(info, 20480));
    LoRaPacket packet = LoRaPacket.decode(new LoRaPacket(65535, 254, 255, new byte[249]).encode());
    assertTrue(packet.matches(65535, 1));
    assertFalse(packet.matches(65535, 254));
    assertFalse(packet.matches(1, 2));
    assertNull(LoRaPacket.decode(null));
    assertNull(LoRaPacket.decode(new byte[256]));
    assertThrows(IllegalArgumentException.class, () -> new LoRaPacket(0, 0, 1, new byte[1]));
    assertThrows(IllegalArgumentException.class, () -> new LoRaPacket(0, 255, 1, new byte[1]));
    assertThrows(IllegalArgumentException.class, () -> new LoRaPacket(0, 1, 0, new byte[1]));
    assertThrows(IllegalArgumentException.class, () -> new LoRaPacket(0, 1, 2, new byte[250]));
    assertThrows(IllegalArgumentException.class, () -> new LoRaPacket(0, 1, 2, new byte[0]));
  }
}
