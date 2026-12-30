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

import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.route.link.LinkState;

public class Connecting extends State {

  public Connecting(EndPointConnection connection) {
    super(connection);
  }

  @Override
  public void execute() {
    String protocol = endPointConnection.getUrl().getProtocol();
    if (endPointConnection.getProtocol() != null && endPointConnection.getProtocol().isTransportReady()) {
      endPointConnection.getProtocol().setConnected(true);
      return;
    }
    boolean assumeConnected = (endPointConnection.getProtocol() != null && endPointConnection.getProtocol().getName() != null && endPointConnection.getProtocol().getName().equalsIgnoreCase("CoT"));
    if (protocol.equalsIgnoreCase("udp") ||
        protocol.equalsIgnoreCase("serial") ||
        assumeConnected) {
      // This is a UDP connection, we are connected by default
      try {
        endPointConnection.handleNewEndPoint(endPointConnection.getProtocol().getEndPoint());
      } catch (Throwable e) {
        endPointConnection.scheduleState(new Disconnected(endPointConnection));
      }
    }
    if(protocol.equalsIgnoreCase("noop")) {
      endPointConnection.getProtocol().setConnected(true);
    }
    // Need to wait for the protocol to be established before we can move on
  }

  @Override
  public String getName() {
    return "Connecting";
  }

  @Override
  public LinkState getLinkState() {
    return LinkState.CONNECTING;
  }
}
