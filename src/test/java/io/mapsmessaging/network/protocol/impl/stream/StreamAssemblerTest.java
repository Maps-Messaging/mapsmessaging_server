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

package io.mapsmessaging.network.protocol.impl.stream;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamAssemblyType;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamEndianness;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.fail;

class StreamAssemblerTest {

  @Test
  void fragmentedAndCoalescedLines() throws IOException {
    StreamAssembler assembler = assembler(StreamAssemblyType.AUTO, 128, false);
    List<String> events = new ArrayList<>();
    accept(assembler, "$GPG", events);
    accept(assembler, "GA,1\r", events);
    accept(assembler, "\n$GPRMC,2\n", events);
    assertEquals(List.of("$GPGGA,1", "$GPRMC,2"), events);
  }

  @Test
  void jsonIgnoresLeadingBytesAndQuotedBraces() throws IOException {
    StreamAssembler assembler = assembler(StreamAssemblyType.JSON, 128, false);
    List<String> events = new ArrayList<>();
    accept(assembler, "junk{\"nested\":{\"value\":\"}", events);
    accept(assembler, "\\\"x\"}}{\"n\":2}", events);
    assertEquals(List.of("{\"nested\":{\"value\":\"}\\\"x\"}}", "{\"n\":2}"), events);
  }

  @Test
  void lengthPrefixesAcrossReadsAndByteOrders() throws IOException {
    for (StreamEndianness order : StreamEndianness.values()) {
      for (int width = 1; width <= 4; width++) {
        StreamAssembler assembler = new StreamAssembler(StreamAssemblyType.LENGTH_PREFIX, 128, width, order, false);
        List<String> events = new ArrayList<>();
        byte[] prefix = new byte[width];
        prefix[order == StreamEndianness.BIG ? width - 1 : 0] = 2;
        for (byte value : prefix) {
          assembler.accept(ByteBuffer.wrap(new byte[]{value}), bytes -> events.add(new String(bytes, StandardCharsets.UTF_8)));
        }
        accept(assembler, "a", events);
        accept(assembler, "b", events);
        assertEquals(List.of("ab"), events);
      }
    }
  }

  @Test
  void unsignedOversizeLengthRejected() {
    StreamAssembler assembler = new StreamAssembler(StreamAssemblyType.LENGTH_PREFIX, 8, 4, StreamEndianness.BIG, false);
    assertThrows(IOException.class, () -> assembler.accept(ByteBuffer.wrap(new byte[]{(byte) 0xff, 0, 0, 0}), bytes -> fail()));
  }

  @Test
  void lineLimitResetsAssembler() throws IOException {
    StreamAssembler assembler = assembler(StreamAssemblyType.LINE, 4, false);
    List<String> events = new ArrayList<>();
    assertThrows(IOException.class, () -> accept(assembler, "abcde", events));
    accept(assembler, "abcd\n", events);
    assertEquals(List.of("abcd"), events);
  }

  @Test
  void datagramsAreIndependent() throws IOException {
    StreamAssembler assembler = assembler(StreamAssemblyType.AUTO, 128, true);
    List<String> events = new ArrayList<>();
    accept(assembler, "one", events);
    accept(assembler, "two", events);
    assertEquals(List.of("one", "two"), events);
    StreamAssembler lines = assembler(StreamAssemblyType.LINE, 128, true);
    assertThrows(IOException.class, () -> accept(lines, "partial", events));
    accept(lines, "complete\n", events);
    assertEquals(List.of("one", "two", "complete"), events);
  }

  private static StreamAssembler assembler(StreamAssemblyType mode, int limit, boolean datagram) {
    return new StreamAssembler(mode, limit, 4, StreamEndianness.BIG, datagram);
  }

  private static void accept(StreamAssembler assembler, String text, List<String> events) throws IOException {
    assembler.accept(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)), bytes -> events.add(new String(bytes, StandardCharsets.UTF_8)));
  }
}
