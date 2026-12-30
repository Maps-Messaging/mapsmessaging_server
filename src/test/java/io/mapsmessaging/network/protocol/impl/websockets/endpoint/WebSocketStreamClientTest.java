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

package io.mapsmessaging.network.protocol.impl.websockets.endpoint;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.network.StreamSourceAddress;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.protocol.impl.websockets.Connecting;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

class WebSocketStreamClientTest {

  @Test
  void upgradePreservesCoalescedFramesAndSendsMaskedSubscription() throws Exception {
    List<String> messages = new ArrayList<>();
    List<byte[]> outgoing = new ArrayList<>();
    StreamProtocolConfigDTO config = new StreamProtocolConfigDTO();
    config.setInitialRequest("subscribe");
    WebSocketStreamClient client = new WebSocketStreamClient(StreamSourceAddress.webUri("wss://example.org/feed?q=1"), config,
        bytes -> messages.add(new String(bytes, StandardCharsets.UTF_8)), (bytes, completion) -> outgoing.add(bytes), () -> {});
    assertFalse(client.isReady());
    String request = new String(client.request(), StandardCharsets.US_ASCII);
    assertTrue(request.startsWith("GET /feed?q=1 HTTP/1.1\r\n"));
    byte[] response = response(client).getBytes(StandardCharsets.US_ASCII);
    int cut = response.length - 2;
    client.receive(new Packet(ByteBuffer.wrap(response, 0, cut)));
    assertFalse(client.isReady());
    ByteBuffer remainder = ByteBuffer.allocate(2 + 5);
    remainder.put(response, cut, 2).put((byte) 0x81).put((byte) 3).put("one".getBytes(StandardCharsets.US_ASCII)).flip();
    client.receive(new Packet(remainder));
    assertTrue(client.isReady());
    assertEquals(List.of("one"), messages);
    assertEquals(1, outgoing.size());
    assertArrayEquals("subscribe".getBytes(StandardCharsets.UTF_8), unmask(outgoing.getFirst(), 1));
  }

  @Test
  void fragmentedMessagesAndPingPongAndClose() throws Exception {
    List<String> messages = new ArrayList<>();
    List<byte[]> outgoing = new ArrayList<>();
    List<Runnable> completions = new ArrayList<>();
    AtomicBoolean closed = new AtomicBoolean();
    WebSocketStreamClient client = new WebSocketStreamClient(StreamSourceAddress.webUri("ws://example.org/"),
        new StreamProtocolConfigDTO(), bytes -> messages.add(new String(bytes, StandardCharsets.UTF_8)),
        (bytes, completion) -> {
          outgoing.add(bytes);
          if (completion != null) completions.add(completion);
        }, () -> closed.set(true));
    client.receive(new Packet(ByteBuffer.wrap(response(client).getBytes(StandardCharsets.US_ASCII))));
    accept(client, 0x01, 2, 'a', 'b', 0x89, 1, 'p');
    assertTrue(messages.isEmpty());
    assertArrayEquals(new byte[]{'p'}, unmask(outgoing.getFirst(), 10));
    accept(client, 0x80, 1, 'c', 0x82, 1, 'd');
    assertEquals(List.of("abc", "d"), messages);
    accept(client, 0x88, 2, 3, 232);
    assertTrue(client.isClosing());
    assertFalse(closed.get());
    assertArrayEquals(new byte[]{3, (byte) 232}, unmask(outgoing.getLast(), 8));
    assertEquals(1, completions.size());
    completions.getFirst().run();
    assertTrue(closed.get());
  }

  @Test
  void rejectsIncorrectAcceptKeyAndMaskedServerFrame() throws Exception {
    List<byte[]> outgoing = new ArrayList<>();
    WebSocketStreamClient rejected = client(outgoing);
    assertThrows(IOException.class, () -> rejected.receive(new Packet(ByteBuffer.wrap(
        "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: invalid\r\n\r\n"
            .getBytes(StandardCharsets.US_ASCII)))));
    assertFalse(rejected.isReady());

    WebSocketStreamClient client = client(outgoing);
    client.receive(new Packet(ByteBuffer.wrap(response(client).getBytes(StandardCharsets.US_ASCII))));
    accept(client, 0x81, 0x81, 1, 2, 3, 4, 'a');
    assertTrue(client.isClosing());
    assertArrayEquals(new byte[]{3, (byte) 234}, unmask(outgoing.getLast(), 8));
  }

  @Test
  void clientMaskingHandlesAllLengthForms() {
    for (int length : new int[]{0, 125, 126, 65535, 65536}) {
      byte[] payload = new byte[length];
      Arrays.fill(payload, (byte) 42);
      assertArrayEquals(payload, unmask(WebSocketClientFrame.encode(2, payload), 2));
    }
  }

  private static WebSocketStreamClient client(List<byte[]> outgoing) throws IOException {
    return new WebSocketStreamClient(StreamSourceAddress.webUri("ws://example.org/"),
        new StreamProtocolConfigDTO(), bytes -> fail("Unexpected publication"),
        (bytes, completion) -> outgoing.add(bytes), () -> {});
  }

  private static String response(WebSocketStreamClient client) throws Exception {
    String key = new String(client.request(), StandardCharsets.US_ASCII).lines()
        .filter(line -> line.startsWith("Sec-WebSocket-Key: ")).findFirst().orElseThrow().substring("Sec-WebSocket-Key: ".length());
    String accept = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1")
        .digest((key + Connecting.MAGIC_STRING).getBytes(StandardCharsets.US_ASCII)));
    return "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Accept: " + accept + "\r\n\r\n";
  }

  private static void accept(WebSocketStreamClient client, int... values) throws IOException {
    for (int value : values) {
      client.receive(new Packet(ByteBuffer.wrap(new byte[]{(byte) value})));
    }
  }

  private static byte[] unmask(byte[] encoded, int opcode) {
    ByteBuffer buffer = ByteBuffer.wrap(encoded);
    assertEquals(0x80 | opcode, Byte.toUnsignedInt(buffer.get()));
    int indicator = Byte.toUnsignedInt(buffer.get());
    assertTrue((indicator & 0x80) != 0);
    int size = indicator & 0x7f;
    if (size == 126) size = Short.toUnsignedInt(buffer.getShort());
    else if (size == 127) size = Math.toIntExact(buffer.getLong());
    byte[] mask = new byte[4];
    buffer.get(mask);
    byte[] payload = new byte[size];
    for (int i = 0; i < payload.length; i++) {
      payload[i] = (byte) (buffer.get() ^ mask[i & 3]);
    }
    assertFalse(buffer.hasRemaining());
    return payload;
  }
}
