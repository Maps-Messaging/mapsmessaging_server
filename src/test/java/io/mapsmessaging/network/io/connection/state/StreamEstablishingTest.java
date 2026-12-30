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

package io.mapsmessaging.network.io.connection.state;

import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.EndPointURL;
import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.protocol.impl.stream.StreamProtocol;
import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isA;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StreamEstablishingTest {

  @Test
  void failed_start_and_close_log_both_causes_and_schedule_retry() throws IOException {
    EndPointConnection connection = mock(EndPointConnection.class);
    StreamProtocol stream = mock(StreamProtocol.class);
    Logger logger = mock(Logger.class);
    EndPointURL url = new EndPointURL("tcp://localhost:1234");
    when(connection.getLogger()).thenReturn(logger);
    when(connection.getUrl()).thenReturn(url);
    when(connection.getProtocol()).thenReturn(stream);
    when(connection.isRunning()).thenReturn(true);
    StreamEstablishing state = new StreamEstablishing(connection);
    when(connection.getState()).thenReturn(state);
    IOException startup = new IOException("start");
    IOException cleanup = new IOException("close");
    doThrow(startup).when(stream).startStream();
    doThrow(cleanup).when(stream).close();

    state.execute();

    verify(logger).log(eq(ServerLogMessages.NETWORK_STREAM_ESTABLISHMENT_FAILED), same(startup), same(url));
    verify(logger).log(eq(ServerLogMessages.NETWORK_STREAM_CLOSE_FAILED), same(cleanup));
    verify(connection).scheduleStateIfCurrent(same(state), isA(Delayed.class));
  }
}
