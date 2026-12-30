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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.Objects;

/** One assembler per connection. Incoming bytes are consumed exactly once. */
public final class StreamAssembler {

  private final StreamAssemblyType type;
  private final int maxBufferSize;
  private final int lengthFieldSize;
  private final StreamEndianness endianness;
  private final boolean datagram;
  private final ByteArrayOutputStream payload;
  private int depth;
  private boolean quoted;
  private boolean escaped;
  private int prefixBytes;
  private long length;
  private boolean readingPayload;

  public StreamAssembler(StreamAssemblyType type, int maxBufferSize, int lengthFieldSize, StreamEndianness endianness, boolean datagram) {
    if (maxBufferSize <= 0 || lengthFieldSize < 1 || lengthFieldSize > 4) {
      throw new IllegalArgumentException("Invalid stream payload limit or length prefix width");
    }
    Objects.requireNonNull(type, "assemblyType");
    this.type = type == StreamAssemblyType.AUTO ? (datagram ? StreamAssemblyType.NOOP : StreamAssemblyType.LINE) : type;
    this.maxBufferSize = maxBufferSize;
    this.lengthFieldSize = lengthFieldSize;
    this.endianness = Objects.requireNonNull(endianness, "endianness");
    this.datagram = datagram;
    payload = new ByteArrayOutputStream(Math.min(maxBufferSize, 1024));
  }

  public void accept(ByteBuffer input, StreamPayloadHandler handler) throws IOException {
    try {
      if (type == StreamAssemblyType.NOOP) {
        if (input.remaining() > maxBufferSize) {
          throw new IOException("Stream payload exceeds configured limit");
        }
        byte[] bytes = new byte[input.remaining()];
        input.get(bytes);
        if (bytes.length != 0) {
          handler.complete(bytes);
        }
        return;
      }
      while (input.hasRemaining()) {
        byte value = input.get();
        switch (type) {
          case LINE -> line(value, handler);
          case JSON -> json(value, handler);
          case LENGTH_PREFIX -> lengthPrefixed(value, handler);
          default -> throw new IllegalStateException("Unresolved stream assembly mode");
        }
      }
      if (datagram && (payload.size() != 0 || depth != 0 || prefixBytes != 0 || readingPayload)) {
        throw new IOException("Incomplete frame at datagram boundary");
      }
    } catch (IOException | RuntimeException failure) {
      reset();
      throw failure;
    } finally {
      if (datagram) {
        reset();
      }
    }
  }

  /** A complete HTTP body may end without the final line delimiter. */
  public void finish(StreamPayloadHandler handler) throws IOException {
    if (type == StreamAssemblyType.LINE && payload.size() > 0) {
      line((byte) '\n', handler);
    } else if (depth != 0 || prefixBytes != 0 || readingPayload || payload.size() != 0) {
      reset();
      throw new IOException("Incomplete stream frame at end of response");
    }
  }

  private void line(byte value, StreamPayloadHandler handler) throws IOException {
    if (value == '\n') {
      byte[] bytes = payload.toByteArray();
      payload.reset();
      int size = bytes.length;
      if (size > 0 && bytes[size - 1] == '\r') {
        size--;
      }
      if (size > 0) {
        handler.complete(size == bytes.length ? bytes : Arrays.copyOf(bytes, size));
      }
    } else {
      append(value);
    }
  }

  private void json(byte value, StreamPayloadHandler handler) throws IOException {
    if (depth == 0) {
      if (value != '{') {
        return;
      }
      depth = 1;
      append(value);
      return;
    }
    append(value);
    if (quoted) {
      if (escaped) {
        escaped = false;
      } else if (value == '\\') {
        escaped = true;
      } else if (value == '"') {
        quoted = false;
      }
    } else if (value == '"') {
      quoted = true;
    } else if (value == '{') {
      depth++;
    } else if (value == '}' && --depth == 0) {
      emit(handler);
    }
  }

  private void lengthPrefixed(byte value, StreamPayloadHandler handler) throws IOException {
    if (!readingPayload) {
      int unsigned = Byte.toUnsignedInt(value);
      length = endianness == StreamEndianness.BIG ? (length << 8) | unsigned : length | ((long) unsigned << (prefixBytes * 8));
      if (++prefixBytes == lengthFieldSize) {
        if (length > maxBufferSize) {
          throw new IOException("Declared stream payload exceeds configured limit");
        }
        readingPayload = true;
        if (length == 0) {
          emit(handler);
        }
      }
      return;
    }
    append(value);
    if (payload.size() == length) {
      emit(handler);
    }
  }

  private void append(byte value) throws IOException {
    if (payload.size() >= maxBufferSize) {
      throw new IOException("Stream payload exceeds configured limit");
    }
    payload.write(value);
  }

  private void emit(StreamPayloadHandler handler) throws IOException {
    byte[] bytes = payload.toByteArray();
    reset();
    handler.complete(bytes);
  }

  private void reset() {
    payload.reset();
    depth = 0;
    quoted = false;
    escaped = false;
    prefixBytes = 0;
    length = 0;
    readingPayload = false;
  }
}
