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

import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.lora.api.LoRaLink;
import io.mapsmessaging.lora.api.LoRaListener;
import io.mapsmessaging.lora.api.ReceiveEvent;
import io.mapsmessaging.lora.api.SendRequest;
import io.mapsmessaging.lora.api.StateEvent;
import io.mapsmessaging.lora.api.StateEventType;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.network.io.impl.lora.LoRaDevice.JoinState;
import io.mapsmessaging.network.io.impl.lora.LoRaDevice.State;
import lombok.Getter;
import lombok.Setter;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/** One modem session. Retiring the session prevents late callbacks and new submissions before close. */
final class LoRaConnection implements LoRaListener, AutoCloseable {

  private static final Logger LOGGER = LoggerFactory.getLogger(LoRaConnection.class);
  private final LoRaDevice device;
  private final LoRaLink link;
  private final WorkMode mode;
  private int sendsInFlight;
  private boolean ready;
  private boolean disconnected;
  @Getter
  @Setter
  private volatile int mtu = LoRaPacket.MTU;

  LoRaConnection(LoRaDevice device, LoRaLink link, WorkMode mode) {
    this.device = device;
    this.link = link;
    this.mode = mode;
  }

  synchronized boolean isReady() {
    return ready && !disconnected;
  }

  synchronized boolean beginJoin() {
    if (!isReady()) {
      return false;
    }
    ready = false;
    device.updateJoin(JoinState.JOINING);
    return true;
  }

  synchronized boolean isDisconnected() {
    return disconnected;
  }

  synchronized void activate() throws IOException {
    if (disconnected) {
      throw new IOException("Modem disconnected during configuration");
    }
    ready = true;
    device.transition(mode == WorkMode.P2P ? State.RECEIVING : State.READY);
  }

  synchronized void retire() {
    disconnected = true;
  }

  @Override
  public void close() {
    try {
      link.removeListener(this);
    } finally {
      link.close();
    }
  }

  void send(byte[] bytes, int fPort, boolean confirmed) throws IOException {
    boolean wan = mode == WorkMode.LORAWAN;
    SendRequest request = SendRequest.builder().payload(bytes).workMode(mode).port(wan ? fPort : null).confirmed(wan && confirmed).build();
    CompletableFuture<Void> pending;
    synchronized (this) {
      if (!isReady()) {
        throw new IOException("LoRa modem unavailable");
      }
      sendsInFlight++;
      try {
        pending = link.send(request);
      } catch (RuntimeException failure) {
        finishSend();
        throw failure;
      }
    }
    try {
      LoRaDevice.await(pending);
    } finally {
      finishSend();
    }
  }

  private synchronized void finishSend() {
    if (--sendsInFlight == 0 && !disconnected && device.transmitting()) {
      device.transition(mode == WorkMode.P2P ? State.RECEIVING : State.READY);
    }
  }

  synchronized void fail(String reason) {
    if (!disconnected) {
      disconnected = true;
      device.recover(this, reason);
    }
  }

  void join() throws IOException {
    device.updateJoin(JoinState.JOINING);
    try {
      LoRaDevice.await(link.join());
      synchronized (this) {
        if (disconnected) {
          throw new IOException("LoRaWAN join failed");
        }
        device.updateJoin(JoinState.JOINED);
      }
    } catch (IOException | RuntimeException failure) {
      joinFailed();
      throw failure;
    }
  }

  private synchronized void joinFailed() {
    device.updateJoin(JoinState.FAILED);
    fail("join");
  }

  @Override
  public synchronized void onState(StateEvent event) {
    if (disconnected) {
      return;
    }
    LOGGER.log(ServerLogMessages.LORA_MODEM_EVENT, device.getName(), event.getType());
    switch (event.getType()) {
      case DISCONNECTED -> fail("disconnect");
      case ERROR -> {
        // The current RAK AT catalog pauses continuous reception before each P2P send.
        // maps-lora exposes RECEIVE_STOPPED through the fallback ERROR event.
        boolean transmitPause = mode == WorkMode.P2P && sendsInFlight > 0 && "RECEIVE_STOPPED".equals(event.getDetail());
        if (!transmitPause) {
          fail("error");
        }
      }
      case MODE_CHANGED, CONNECTED -> {
        if (ready) {
          fail("modem reset");
        }
      }
      case JOIN_FAILED -> joinFailed();
      case JOIN_STARTED -> device.updateJoin(JoinState.JOINING);
      case JOINED -> device.updateJoin(JoinState.JOINED);
      case TRANSMIT_STARTED -> device.transition(State.TRANSMITTING);
      case TRANSMIT_DONE -> device.transition(mode == WorkMode.P2P ? State.RECEIVING : State.READY);
      case ACK_RECEIVED, ACK_TIMEOUT -> device.recordAck(event.getType() == StateEventType.ACK_RECEIVED);
      case RECEIVE_STARTED -> device.transition(State.RECEIVING);
      case RECEIVE_TIMEOUT -> {
        if (mode == WorkMode.P2P) {
          fail("receive timeout");
        }
      }
      default -> { /* Catalog and provisioning events are informational. */ }
    }
  }

  @Override
  public synchronized void onReceive(ReceiveEvent event) {
    if (!disconnected && event.getWorkMode() == mode) {
      device.route(event);
    }
  }
}
