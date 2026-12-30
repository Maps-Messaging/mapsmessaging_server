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

package io.mapsmessaging.network.protocol.impl.http;

import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.network.StreamSourceAddress;
import io.mapsmessaging.network.io.Packet;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class HttpStreamClientTest {

  @Test
  void requestPreservesEscapedPathHeadersAndUtf8BodyLength() throws IOException {
    byte[] body = "é".getBytes(StandardCharsets.UTF_8);
    byte[] bytes = HttpRequestEncoder.request(StreamSourceAddress.webUri("https://example.org:8443/a%2Fb?q=x%20y"), "POST",
        Map.of("Authorization", "Bearer test"), body);
    String request = new String(bytes, StandardCharsets.ISO_8859_1);
    assertTrue(request.startsWith("POST /a%2Fb?q=x%20y HTTP/1.1\r\nHost: example.org:8443\r\n"));
    assertTrue(request.contains("Content-Length: 2\r\n"));
    assertTrue(request.contains("Authorization: Bearer test\r\n"));
    assertArrayEquals(body, Arrays.copyOfRange(bytes, bytes.length - body.length, bytes.length));
    assertThrows(IOException.class, () -> HttpRequestEncoder.request(StreamSourceAddress.webUri("https://example.org/"),
        "GET", Map.of("X-Test", "a\r\nInjected: b"), new byte[0]));
    assertThrows(IOException.class, () -> HttpRequestEncoder.request(StreamSourceAddress.webUri("https://example.org/"),
        "GET", Map.of("content-length", "10"), new byte[0]));
  }

  @Test
  void fragmentedContentLengthResponsePublishesOnlyWhenComplete() throws IOException {
    List<String> events = new ArrayList<>();
    HttpStreamClient client = pollClient(events, 128);
    receive(client, "HTTP/1.1 200 OK\r\nContent-Length: 7\r\n\r\n{\"x\":");
    assertTrue(client.isReady());
    assertFalse(client.isComplete());
    assertTrue(events.isEmpty());
    receive(client, "1}");
    assertTrue(client.isComplete());
    assertEquals(List.of("{\"x\":1}"), events);
  }

  @Test
  void fragmentedChunkedResponseAndInterimHeaders() throws IOException {
    List<String> events = new ArrayList<>();
    HttpStreamClient client = pollClient(events, 128);
    byte[] wire = ("HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nTransfer-Encoding: chunked\r\n\r\n"
        + "3\r\nabc\r\n2\r\nde\r\n0\r\nX-Test: ok\r\n\r\n").getBytes(StandardCharsets.US_ASCII);
    for (byte value : wire) {
      client.receive(new Packet(ByteBuffer.wrap(new byte[]{value})));
    }
    assertTrue(client.isComplete());
    assertEquals(List.of("abcde"), events);
  }

  @Test
  void cleanCloseDelimitedResponseVersusTruncatedContentLength() throws IOException {
    List<String> events = new ArrayList<>();
    HttpStreamClient client = pollClient(events, 128);
    receive(client, "HTTP/1.1 200 OK\r\nConnection: close\r\n\r\nabc");
    assertFalse(client.isComplete());
    assertTrue(events.isEmpty());
    client.endOfInput();
    assertTrue(client.isComplete());
    assertEquals(List.of("abc"), events);

    events.clear();
    HttpStreamClient incomplete = pollClient(events, 128);
    receive(incomplete, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabc");
    assertThrows(IOException.class, incomplete::endOfInput);
    assertTrue(events.isEmpty());
  }

  @Test
  void rejectsNonSuccessResponseAndOversizedDocuments() {
    List<String> events = new ArrayList<>();
    HttpStreamClient rejected = assertDoesNotThrow(() -> pollClient(events, 128));
    assertThrows(IOException.class, () -> receive(rejected, "HTTP/1.1 404 Not Found\r\nContent-Length: 3\r\n\r\nbad"));
    HttpStreamClient oversized = assertDoesNotThrow(() -> pollClient(events, 3));
    assertThrows(IOException.class, () -> receive(oversized, "HTTP/1.1 200 OK\r\nContent-Length: 4\r\n\r\nabcd"));
    assertTrue(events.isEmpty());
  }

  @Test
  void continuousSsePreservesMultilineEventBoundaries() throws IOException {
    List<String> events = new ArrayList<>();
    StreamProtocolConfigDTO config = new StreamProtocolConfigDTO();
    HttpStreamClient client = new HttpStreamClient(StreamSourceAddress.webUri("https://example.org/events"),
        config, bytes -> events.add(new String(bytes, StandardCharsets.UTF_8)));
    receive(client, "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream; charset=utf-8\r\n\r\n: heartbeat\r\ndata: one\r");
    receive(client, "\ndata: two\r\n\r\ndata: three\n\n");
    assertTrue(client.isReady());
    assertFalse(client.isComplete());
    assertEquals(List.of("one\ntwo", "three"), events);
  }

  @Test
  void headResponseHasNoBodyEvenAfterInterimResponse() throws IOException {
    List<String> events = new ArrayList<>();
    StreamProtocolConfigDTO config = new StreamProtocolConfigDTO();
    config.setPollInterval(1000);
    config.setHttpMethod("HEAD");
    HttpStreamClient client = new HttpStreamClient(StreamSourceAddress.webUri("https://example.org/"),
        config, bytes -> events.add(new String(bytes, StandardCharsets.UTF_8)));
    receive(client, "HTTP/1.1 100 Continue\r\n\r\nHTTP/1.1 200 OK\r\nContent-Length: 123\r\n\r\n");
    assertTrue(client.isComplete());
    assertTrue(events.isEmpty());
  }

  private static HttpStreamClient pollClient(List<String> events, int limit) throws IOException {
    StreamProtocolConfigDTO config = new StreamProtocolConfigDTO();
    config.setPollInterval(1000);
    config.setMaxBufferSize(limit);
    return new HttpStreamClient(StreamSourceAddress.webUri("https://example.org/data"), config,
        bytes -> events.add(new String(bytes, StandardCharsets.UTF_8)));
  }

  private static void receive(HttpStreamClient client, String text) throws IOException {
    Packet packet = new Packet(ByteBuffer.wrap(text.getBytes(StandardCharsets.UTF_8)));
    client.receive(packet);
    assertFalse(packet.hasRemaining());
  }
}
