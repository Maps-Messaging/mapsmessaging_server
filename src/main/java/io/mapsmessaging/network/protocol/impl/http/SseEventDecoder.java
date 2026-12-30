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

import io.mapsmessaging.network.protocol.impl.stream.StreamPayloadHandler;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/** Extracts SSE data fields, preserving multiline events and ignoring comments/metadata. */
public final class SseEventDecoder {

  private final int limit;
  private final ByteArrayOutputStream line = new ByteArrayOutputStream();
  private final ByteArrayOutputStream data = new ByteArrayOutputStream();
  private boolean dataSeen;
  private boolean previousCr;
  private boolean firstLine = true;

  public SseEventDecoder(int limit) {
    if (limit <= 0) {
      throw new IllegalArgumentException("Invalid SSE payload limit");
    }
    this.limit = limit;
  }

  public void accept(ByteBuffer input, StreamPayloadHandler handler) throws IOException {
    while (input.hasRemaining()) {
      byte value = input.get();
      if (previousCr) {
        previousCr = false;
        if (value == '\n') {
          continue;
        }
      }
      if (value == '\r' || value == '\n') {
        previousCr = value == '\r';
        processLine(handler);
      } else {
        if (line.size() >= limit) {
          throw new IOException("SSE line exceeds configured payload limit");
        }
        line.write(value);
      }
    }
  }

  private void processLine(StreamPayloadHandler handler) throws IOException {
    byte[] bytes = line.toByteArray();
    line.reset();
    if (firstLine) {
      firstLine = false;
      if (bytes.length >= 3 && bytes[0] == (byte) 0xef && bytes[1] == (byte) 0xbb && bytes[2] == (byte) 0xbf) {
        bytes = Arrays.copyOfRange(bytes, 3, bytes.length);
      }
    }
    if (bytes.length == 0) {
      if (dataSeen) {
        byte[] event = data.toByteArray();
        data.reset();
        dataSeen = false;
        handler.complete(event);
      }
      return;
    }
    int separator = 0;
    while (separator < bytes.length && bytes[separator] != ':') {
      separator++;
    }
    if (!"data".equals(new String(bytes, 0, separator, StandardCharsets.US_ASCII))) {
      return;
    }
    int start = Math.min(separator + 1, bytes.length);
    if (start < bytes.length && bytes[start] == ' ') {
      start++;
    }
    int count = bytes.length - start;
    if ((long) data.size() + count + (dataSeen ? 1 : 0) > limit) {
      throw new IOException("SSE event exceeds configured payload limit");
    }
    if (dataSeen) {
      data.write('\n');
    }
    data.write(bytes, start, count);
    dataSeen = true;
  }
}
