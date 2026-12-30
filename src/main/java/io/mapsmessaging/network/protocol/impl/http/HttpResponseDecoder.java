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

import org.eclipse.jetty.http.HttpException;
import org.eclipse.jetty.http.HttpField;
import org.eclipse.jetty.http.HttpParser;
import org.eclipse.jetty.http.HttpVersion;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Incremental HTTP response parsing using only Jetty's HTTP codec. */
public final class HttpResponseDecoder implements HttpParser.ResponseHandler {

  private final HttpParser parser;
  private final HttpResponseListener listener;
  private final boolean upgrade;
  private final boolean headResponse;
  private final Map<String, String> headers = new LinkedHashMap<>();
  private HttpVersion version;
  private int status;
  private boolean headersReady;
  private ByteBuffer content;
  private boolean messageReady;
  private boolean complete;
  private IOException failure;

  public HttpResponseDecoder(HttpResponseListener listener, boolean upgrade, boolean headResponse) {
    this.listener = listener;
    this.upgrade = upgrade;
    this.headResponse = headResponse;
    parser = new HttpParser(this, HttpRequestEncoder.MAX_HEADER_BYTES);
    parser.setHeadResponse(headResponse);
  }

  public void accept(ByteBuffer input) throws IOException {
    while (!complete) {
      int position = input.position();
      parser.parseNext(input);
      if (failure != null) {
        throw failure;
      }
      boolean interim = status >= 100 && status < 200 && status != 101;
      boolean event = headersReady || content != null || messageReady;
      if (headersReady) {
        headersReady = false;
        if (!interim) {
          listener.onHeaders(version, status, Map.copyOf(headers));
          if (upgrade && status == 101) {
            complete = true;
            return; // Preserve bytes after the HTTP upgrade for the WebSocket decoder.
          }
        }
      }
      if (content != null) {
        ByteBuffer body = content;
        content = null;
        if (!interim) {
          listener.onContent(body);
        }
      }
      if (messageReady) {
        messageReady = false;
        if (interim) {
          parser.reset();
          parser.setHeadResponse(headResponse);
          headers.clear();
          status = 0;
          continue;
        }
        complete = true;
        listener.onComplete();
        return;
      }
      if (!event && input.position() == position) {
        if (input.hasRemaining()) {
          throw new IOException("HTTP parser did not consume response bytes");
        }
        return;
      }
    }
  }

  public void endOfInput() throws IOException {
    if (!complete) {
      // Only an explicitly close-delimited body may be completed by EOF. Jetty also
      // tolerates an incomplete final trailer section, which must not complete a poll.
      if (!parser.isState(HttpParser.State.EOF_CONTENT)) {
        throw new IOException("Incomplete HTTP response");
      }
      parser.atEOF();
      accept(ByteBuffer.allocate(0));
      if (!complete) {
        throw new IOException("Incomplete HTTP response");
      }
    }
  }

  public boolean isComplete() {
    return complete;
  }

  @Override
  public void startResponse(HttpVersion responseVersion, int responseStatus, String reason) {
    version = responseVersion;
    status = responseStatus;
    headers.clear();
  }

  @Override
  public void parsedHeader(HttpField field) {
    headers.merge(field.getName().toLowerCase(Locale.ROOT), field.getValue(), (first, second) -> first + ", " + second);
  }

  @Override
  public boolean headerComplete() {
    headersReady = true;
    return true;
  }

  @Override
  public boolean content(ByteBuffer item) {
    content = item.slice();
    return true;
  }

  @Override
  public boolean contentComplete() {
    return false;
  }

  @Override
  public boolean messageComplete() {
    messageReady = true;
    return true;
  }

  @Override
  public void earlyEOF() {
    failure = new IOException("HTTP response ended before its declared boundary");
  }

  @Override
  public void badMessage(HttpException error) {
    failure = new IOException("Invalid HTTP response: " + error);
  }
}
