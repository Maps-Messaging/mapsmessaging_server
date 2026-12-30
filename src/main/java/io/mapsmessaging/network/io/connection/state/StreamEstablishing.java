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

import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.stream.StreamProtocol;
import io.mapsmessaging.network.route.link.LinkState;

import java.io.IOException;

public class StreamEstablishing extends State {

  private final Protocol protocol;

  public StreamEstablishing(EndPointConnection connection) {
    super(connection);
    protocol = connection.getProtocol();
  }

  @Override
  public void execute() {
    if (endPointConnection.getState() != this || !endPointConnection.isRunning() || endPointConnection.isPaused()) {
      return;
    }
    try {
      if (!(protocol instanceof StreamProtocol stream)) {
        throw new IOException("Connection has no stream protocol");
      }
      stream.startStream();
      stream.getReady().whenComplete((ignored, failure) -> {
        if (failure == null) {
          if (!endPointConnection.scheduleStateIfCurrent(this, new Established(endPointConnection))) {
            closeProtocol();
          }
        } else {
          fail(failure);
        }
      });
    } catch (IOException | RuntimeException failure) {
      fail(failure);
    }
  }

  private void fail(Throwable failure) {
    if (endPointConnection.getState() != this || !endPointConnection.isRunning() || endPointConnection.isPaused()) {
      return;
    }
    endPointConnection.getLogger().log(ServerLogMessages.END_POINT_CONNECTION_PROTOCOL_FAILED,
        endPointConnection.getUrl(), "stream", failure);
    closeProtocol();
    endPointConnection.scheduleStateIfCurrent(this, new Delayed(endPointConnection));
  }

  @Override
  public void cancel() {
    closeProtocol();
  }

  private void closeProtocol() {
    if (protocol != null) {
      try {
        protocol.close();
      } catch (IOException failure) {
        endPointConnection.getLogger().log(ServerLogMessages.END_POINT_CONNECTION_CLOSE_EXCEPTION, failure);
      }
    }
  }

  @Override
  public String getName() {
    return "StreamEstablishing";
  }

  @Override
  public LinkState getLinkState() {
    return LinkState.CONNECTING;
  }
}
