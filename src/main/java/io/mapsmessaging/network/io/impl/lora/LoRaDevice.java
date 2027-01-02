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

import com.fazecast.jSerialComm.SerialPort;
import io.mapsmessaging.config.LoRaModemConfig;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.dto.rest.lora.LoRaDeviceInfoDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.lora.api.Capabilities;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.lora.DefaultLoRaLinkFactory;
import io.mapsmessaging.lora.LoRaLinkFactory;
import io.mapsmessaging.lora.api.LoRaLink;
import io.mapsmessaging.lora.api.LoRaListener;
import io.mapsmessaging.lora.api.ReceiveEvent;
import io.mapsmessaging.lora.api.SendRequest;
import io.mapsmessaging.lora.api.StateEvent;
import io.mapsmessaging.lora.api.StateEventType;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.network.io.impl.serial.SerialEndPoint;
import io.mapsmessaging.network.io.impl.serial.management.SerialPortScanner;
import io.mapsmessaging.utilities.admin.JMXManager;
import lombok.Getter;

import javax.management.ObjectInstance;
import javax.management.ObjectName;

import java.io.IOException;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Supplier;

/** One server-owned serial port and modem shared by all logical bindings on this radio. */
public class LoRaDevice implements LoRaDeviceMXBean {
  enum State { DISCONNECTED, CONNECTING, CONFIGURING, JOINING, READY, RECEIVING, TRANSMITTING, FAILED }
  enum JoinState { NOT_APPLICABLE, UNKNOWN, JOINING, JOINED, FAILED }

  private static final Logger LOGGER = LoggerFactory.getLogger(LoRaDevice.class);
  private final CopyOnWriteArrayList<LoRaEndPoint> endpoints = new CopyOnWriteArrayList<>();
  private final LoRaLinkFactory factory;
  private final Supplier<SerialPort> lookup;
  private final Object lifecycle = new Object();
  private ScheduledExecutorService monitor;
  private ObjectInstance mbean;
  private SerialPort port;
  private volatile Connection connection;

  private volatile State state = State.DISCONNECTED;
  private volatile JoinState joinState = JoinState.NOT_APPLICABLE;
  private final LongAdder malformed = new LongAdder();
  private final LongAdder crcFailures = new LongAdder();
  private final LongAdder networkMismatches = new LongAdder();
  private final LongAdder addressRejections = new LongAdder();
  private final LongAdder portMismatches = new LongAdder();
  private final LongAdder queueOverflows = new LongAdder();
  private final LongAdder sendFailures = new LongAdder();
  private final LongAdder acknowledgements = new LongAdder();
  private final LongAdder ackTimeouts = new LongAdder();
  private final LongAdder recoveries = new LongAdder();
  private final LongAdder joinFailures = new LongAdder();
  private boolean connectedBefore;

  @Getter
  private final LongAdder packetsSent = new LongAdder();
  @Getter
  private final LongAdder packetsReceived = new LongAdder();
  @Getter
  private final LongAdder bytesReceived = new LongAdder();
  @Getter
  private final LongAdder bytesSent = new LongAdder();
  @Getter
  private volatile LoRaDeviceConfigDTO config;

  LoRaDevice(LoRaDeviceConfigDTO config) {
    this(config, new DefaultLoRaLinkFactory(), null);
  }

  LoRaDevice(LoRaDeviceConfigDTO config, LoRaLinkFactory factory, Supplier<SerialPort> lookup) {
    this.config = config;
    this.factory = factory;
    this.lookup = lookup == null ? () -> findPort(this.config.getSerialDevice()) : lookup;
    resetJoinState();
  }

  private static SerialPort findPort(SerialDeviceDTO serial) {
    SerialPortScanner scanner = SerialPortScanner.getInstance();
    if (serial.getSerialNo() != null && !serial.getSerialNo().isBlank()) {
      return scanner.allocatePortBySerial(serial.getSerialNo());
    }
    String name = serial.getPort();
    return scanner.allocatePort(name.substring(name.lastIndexOf('/') + 1));
  }

  private void resetJoinState() {
    joinState = config.getMode() == WorkMode.LORAWAN ? JoinState.UNKNOWN : JoinState.NOT_APPLICABLE;
  }

  private void transition(State next) {
    if (state != next) {
      State previous = state;
      state = next;
      if (next != State.TRANSMITTING && (previous != State.TRANSMITTING || next == State.FAILED)) {
        LOGGER.log(ServerLogMessages.LORA_STATE, getName(), next);
      }
    }
  }

  @Override
  public LoRaDeviceInfoDTO getStatistics() {
    LoRaDeviceInfoDTO info = new LoRaDeviceInfoDTO();
    info.setName(getName());
    info.setRadio(config.getProvider().name());
    info.setMode(config.getMode().name());
    info.setState(state.name());
    info.setJoinState(joinState.name());
    info.setMaxPayloadBytes(maxPayload());
    info.setPacketsSent(packetsSent.sum());
    info.setPacketsReceived(packetsReceived.sum());
    info.setBytesSent(bytesSent.sum());
    info.setBytesReceived(bytesReceived.sum());
    info.setMalformedPackets(malformed.sum());
    info.setCrcFailures(crcFailures.sum());
    info.setNetworkMismatches(networkMismatches.sum());
    info.setAddressRejections(addressRejections.sum());
    info.setPortMismatches(portMismatches.sum());
    info.setQueueOverflows(queueOverflows.sum());
    info.setSendFailures(sendFailures.sum());
    info.setAcknowledgements(acknowledgements.sum());
    info.setAckTimeouts(ackTimeouts.sum());
    info.setRecoveries(recoveries.sum());
    info.setJoinFailures(joinFailures.sum());
    info.setEndPointInfoList(endpoints.stream().map(LoRaEndPoint::info).toList());
    return info;
  }

  int maxPayload() {
    Connection current = connection;
    return (current == null ? LoRaPacket.MTU : current.mtu) - LoRaPacket.OVERHEAD;
  }

  public String getName() {
    return config.getName();
  }

  public List<LoRaEndPoint> getEndpoints() {
    return List.copyOf(endpoints);
  }

  synchronized void reconfigure(LoRaDeviceConfigDTO next) {
    if (!getName().equals(next.getName()) || config.equals(next)) {
      return;
    }
    if (monitor != null) {
      monitor.shutdownNow();
    }
    synchronized (lifecycle) {
      disconnect();
      config = next;
      resetJoinState();
      transition(State.DISCONNECTED);
    }
    if (!endpoints.isEmpty()) {
      startMonitor();
    }
  }

  private void startMonitor() {
    monitor = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("lora-" + getName()).factory());
    monitor.scheduleWithFixedDelay(this::refresh, 0, 5, TimeUnit.SECONDS);
  }

  synchronized void attach(LoRaEndPoint endpoint) {
    if (!endpoints.addIfAbsent(endpoint)) {
      return;
    }
    endpoint.registerManagement();
    if (monitor == null) {
      mbean = JMXManager.getInstance().register(this, List.of("loRaDevice=" + ObjectName.quote(getName())));
      startMonitor();
    }
  }

  synchronized void detach(LoRaEndPoint endpoint) {
    if (!endpoints.remove(endpoint)) {
      return;
    }
    endpoint.unregisterManagement();
    if (endpoints.isEmpty()) {
      JMXManager.getInstance().unregister(mbean);
      mbean = null;
      monitor.shutdownNow();
      monitor = null;
      synchronized (lifecycle) {
        disconnect();
        transition(State.DISCONNECTED);
      }
    }
  }

  /** Serialise explicit joins with initialisation, retries and port removal. */
  @Override
  public synchronized boolean requestJoin() {
    Connection current = connection;
    if (monitor == null || config.getMode() != WorkMode.LORAWAN || current == null || !current.ready || current.disconnected) {
      return false;
    }
    current.ready = false;
    joinState = JoinState.JOINING;
    transition(State.JOINING);
    monitor.execute(() -> {
      synchronized (lifecycle) {
        if (connection != current || current.disconnected || endpoints.isEmpty()) {
          return;
        }
        try {
          current.join();
          current.ready = true;
        } catch (IOException | RuntimeException failure) {
          LOGGER.log(ServerLogMessages.LORA_LINK_FAILURE, getName(), "join", failure.getClass().getSimpleName());
        }
      }
    });
    return true;
  }

  // Use the scanner's existing inventory. A missing or unplugged modem can return on a different port.
  void refresh() {
    synchronized (lifecycle) {
      refreshPort();
    }
  }

  private void refreshPort() {
    if (endpoints.isEmpty() || Thread.currentThread().isInterrupted()) {
      return;
    }
    try {
      SerialPort found = lookup.get();
      if (port == found && connection != null && !connection.disconnected && port.isOpen()) {
        return;
      }
      disconnect();
      if (found == null) {
        transition(State.DISCONNECTED);
      } else {
        transition(State.CONNECTING);
        connect(found);
        if (connectedBefore) {
          recoveries.increment();
        }
        connectedBefore = true;
      }
    } catch (IOException | RuntimeException failure) {
      if (!Thread.currentThread().isInterrupted()) {
        LOGGER.log(ServerLogMessages.LORA_LINK_FAILURE, getName(), "connect", failure.getClass().getSimpleName());
      }
      disconnect();
      transition(State.FAILED);
    }
  }

  private void connect(SerialPort found) throws IOException {
    synchronized (found) {
      if (found.isOpen()) {
        throw new IOException("Serial port already in use");
      }
      SerialEndPoint.configure(found, config.getSerialDevice());
      if (!found.openPort()) {
        throw new IOException("Cannot open LoRa serial port");
      }
      port = found;
    }
    resetJoinState();
    Connection next = new Connection(factory.create(LoRaModemConfig.linkRequest(config), found));
    connection = next;
    next.link.addListener(next);
    transition(State.CONFIGURING);
    Capabilities capabilities = await(next.link.getCapabilities());
    Integer limit = capabilities.getMaxPayloadBytes();
    if (limit != null) {
      if (limit <= LoRaPacket.OVERHEAD) {
        throw new IOException("LoRa modem cannot carry a MAPS datagram");
      }
      next.mtu = Math.min(limit, LoRaPacket.MTU);
    }
    if (config.getMode() == WorkMode.P2P) {
      await(next.link.configureP2P(LoRaModemConfig.p2p(config.getP2p())));
      await(next.link.startReceive(null)); // continuous receive
    } else {
      await(next.link.configureLoRaWan(LoRaModemConfig.loRaWan(config.getLorawan())));
      if (config.getLorawan().joinOnStartup()) {
        next.join();
      }
    }
    if (next.disconnected) {
      throw new IOException("Modem disconnected during configuration");
    }
    next.ready = true;
    transition(config.getMode() == WorkMode.P2P ? State.RECEIVING : State.READY);
  }

  private void disconnect() {
    Connection previous = connection;
    connection = null;
    if (joinState != JoinState.FAILED) {
      resetJoinState();
    }
    try {
      if (previous != null) {
        try {
          previous.link.removeListener(previous);
        } finally {
          previous.link.close();
        }
      }
    } catch (RuntimeException failure) {
      LOGGER.log(ServerLogMessages.LORA_LINK_FAILURE, getName(), "close", failure.getClass().getSimpleName());
    } finally {
      if (port != null) {
        port.closePort();
        port = null;
      }
    }
  }

  private static <T> T await(CompletableFuture<T> operation) throws IOException {
    try {
      return operation.get(120, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("LoRa operation interrupted", failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IOException("LoRa operation failed", failure);
    }
  }

  void send(LoRaEndPoint endpoint, LoRaPacket packet, int fPort, boolean confirmed) throws IOException {
    Connection current = connection;
    if (!endpoints.contains(endpoint) || current == null || !current.ready || current.disconnected) {
      throw new IOException("LoRa modem unavailable");
    }
    byte[] bytes = packet.encode();
    if (bytes.length > current.mtu) {
      throw new IOException("LoRa datagram exceeds modem capacity");
    }
    boolean wan = config.getMode() == WorkMode.LORAWAN;
    SendRequest request = SendRequest.builder().payload(bytes).workMode(config.getMode()).port(wan ? fPort : null).confirmed(wan && confirmed).build();
    current.sendsInFlight.incrementAndGet();
    try {
      await(current.link.send(request));
      packetsSent.increment();
      bytesSent.add(bytes.length);
    } catch (IOException | RuntimeException failure) {
      sendFailures.increment();
      LOGGER.log(ServerLogMessages.LORA_LINK_FAILURE, getName(), "send", failure.getClass().getSimpleName());
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof TimeoutException || cause instanceof IllegalStateException || (cause != failure && cause instanceof IOException)) {
          current.fail("send");
          break;
        }
      }
      throw failure;
    } finally {
      current.finishSend();
    }
  }

  private final class Connection implements LoRaListener {
    private final LoRaLink link;
    private final AtomicInteger sendsInFlight = new AtomicInteger();
    private volatile int mtu = LoRaPacket.MTU;
    private volatile boolean ready;
    private volatile boolean disconnected;

    Connection(LoRaLink link) {
      this.link = link;
    }

    private synchronized void finishSend() {
      // Some firmware completes the send command without a separate TRANSMIT_DONE.
      if (sendsInFlight.decrementAndGet() == 0 && connection == this && !disconnected && state == State.TRANSMITTING) {
        transition(config.getMode() == WorkMode.P2P ? State.RECEIVING : State.READY);
      }
    }

    private synchronized void fail(String reason) {
      if (connection == this && !disconnected) {
        disconnected = true;
        transition(State.FAILED);
        LOGGER.log(ServerLogMessages.LORA_RECOVERY, getName(), reason);
      }
    }

    private void join() throws IOException {
      joinState = JoinState.JOINING;
      transition(State.JOINING);
      try {
        await(link.join());
        if (joinState == JoinState.FAILED || disconnected) {
          throw new IOException("LoRaWAN join failed");
        }
        joinState = JoinState.JOINED;
        transition(State.READY);
      } catch (IOException | RuntimeException failure) {
        joinFailed();
        throw failure;
      }
    }

    private synchronized void joinFailed() {
      if (joinState != JoinState.FAILED) {
        joinFailures.increment();
        joinState = JoinState.FAILED;
      }
      fail("join");
    }

    @Override
    public synchronized void onState(StateEvent event) {
      if (connection != this || disconnected) {
        return;
      }
      LOGGER.log(ServerLogMessages.LORA_MODEM_EVENT, getName(), event.getType());
      switch (event.getType()) {
        case DISCONNECTED -> fail("disconnect");
        case ERROR -> {
          // The current RAK AT catalog pauses continuous reception before each P2P send.
          // maps-lora exposes RECEIVE_STOPPED through the fallback ERROR event.
          boolean transmitPause = config.getMode() == WorkMode.P2P && sendsInFlight.get() > 0 && "RECEIVE_STOPPED".equals(event.getDetail());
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
        case JOIN_STARTED -> {
          joinState = JoinState.JOINING;
          transition(State.JOINING);
        }
        case JOINED -> {
          joinState = JoinState.JOINED;
          transition(State.READY);
        }
        case TRANSMIT_STARTED -> transition(State.TRANSMITTING);
        case TRANSMIT_DONE -> transition(config.getMode() == WorkMode.P2P ? State.RECEIVING : State.READY);
        case ACK_RECEIVED, ACK_TIMEOUT -> {
          if (event.getType() == StateEventType.ACK_RECEIVED) {
            acknowledgements.increment();
          } else {
            ackTimeouts.increment();
          }
          if (state == State.TRANSMITTING) {
            transition(State.READY);
          }
        }
        case RECEIVE_STARTED -> transition(State.RECEIVING);
        case RECEIVE_TIMEOUT -> {
          if (config.getMode() == WorkMode.P2P) {
            fail("receive timeout");
          }
        }
        default -> { /* Catalog and provisioning events are informational. */ }
      }
    }

    @Override
    public void onReceive(ReceiveEvent event) {
      if (connection != this || disconnected || event.getWorkMode() != config.getMode()) {
        return;
      }
      LoRaPacket.Result result = LoRaPacket.parse(event.getPayload());
      LoRaPacket packet = result.packet();
      if (packet == null) {
        reject(result.rejection() == LoRaPacket.Rejection.CRC ? crcFailures : malformed, result.rejection().name());
        return;
      }
      boolean network = false;
      boolean addressed = false;
      boolean routed = false;
      boolean accepted = false;
      for (LoRaEndPoint endpoint : endpoints) {
        if (packet.networkId() != endpoint.networkId()) {
          continue;
        }
        network = true;
        if (!packet.matches(endpoint.networkId(), endpoint.node())) {
          continue;
        }
        addressed = true;
        if (config.getMode() == WorkMode.LORAWAN && !Integer.valueOf(endpoint.getFPort()).equals(event.getPort())) {
          continue;
        }
        routed = true;
        if (endpoint.receive(packet, event)) {
          accepted = true;
        } else {
          queueOverflows.increment();
        }
      }
      if (accepted) {
        packetsReceived.increment();
        bytesReceived.add(event.getPayload().length);
      } else if (!network) {
        reject(networkMismatches, "network");
      } else if (!addressed) {
        reject(addressRejections, "address");
      } else if (!routed) {
        reject(portMismatches, "fPort");
      }
    }

    private void reject(LongAdder counter, String reason) {
      counter.increment();
      LOGGER.log(ServerLogMessages.LORA_REJECTED, getName(), reason);
    }
  }
}
