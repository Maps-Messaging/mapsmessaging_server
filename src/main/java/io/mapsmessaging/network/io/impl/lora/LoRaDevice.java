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

import io.mapsmessaging.config.LoRaModemConfig;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.lora.LoRaDeviceInfoDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.lora.DefaultLoRaLinkFactory;
import io.mapsmessaging.lora.LoRaLinkFactory;
import io.mapsmessaging.lora.api.Capabilities;
import io.mapsmessaging.lora.api.LoRaLink;
import io.mapsmessaging.lora.api.ReceiveEvent;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.network.io.impl.serial.SerialEndPoint;
import io.mapsmessaging.network.io.impl.serial.management.SerialPortScanner;
import io.mapsmessaging.utilities.admin.JMXManager;
import com.fazecast.jSerialComm.SerialPort;
import lombok.Getter;

import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.LongAdder;
import java.util.regex.Pattern;
import javax.management.ObjectInstance;
import javax.management.ObjectName;

/** One server-owned serial port and modem shared by all logical bindings on this radio. */
public class LoRaDevice implements LoRaDeviceMXBean {
  enum State { DISCONNECTED, CONNECTING, CONFIGURING, JOINING, READY, RECEIVING, TRANSMITTING, FAILED }
  enum JoinState { NOT_APPLICABLE, UNKNOWN, JOINING, JOINED, FAILED }

  private static final Logger LOGGER = LoggerFactory.getLogger(LoRaDevice.class);
  private static final Pattern PRIVATE_DETAIL = Pattern.compile("(?i)AT\\+|\\+EVT:|Unexpected CAPS response:|[\\r\\n]|[0-9a-f]{16}|password|payload[ :=]|key\\s*[:=]");
  private final CopyOnWriteArrayList<LoRaEndPoint> endpoints = new CopyOnWriteArrayList<>();
  private final LoRaLinkFactory factory;
  private final SerialPortScanner scanner;
  private LoRaPortRegistration registration;
  private SerialPort boundPort;
  private String operation;
  // The worker holds this lock during modem operations. Shutdown interrupts it before waiting for cleanup.
  private final Object lifecycle = new Object();
  private ScheduledExecutorService worker;
  private ObjectInstance mbean;
  private SerialPort ownedPort;
  private volatile LoRaConnection connection;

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
    this(config, new DefaultLoRaLinkFactory(), SerialPortScanner.getInstance());
  }

  LoRaDevice(LoRaDeviceConfigDTO config, LoRaLinkFactory factory, SerialPortScanner scanner) {
    this.config = config;
    this.factory = factory;
    this.scanner = scanner;
    resetJoinState();
  }

  private void resetJoinState() {
    joinState = config.getMode() == WorkMode.LORAWAN ? JoinState.UNKNOWN : JoinState.NOT_APPLICABLE;
  }

  void transition(State next) {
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
    LoRaConnection current = connection;
    return (current == null ? LoRaPacket.MTU : current.getMtu()) - LoRaPacket.OVERHEAD;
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
    stopListening();
    config = next;
    resetJoinState();
    if (!endpoints.isEmpty()) {
      listen();
    }
  }

  private void listen() {
    registration = new LoRaPortRegistration(this, config.getSerialDevice());
    registration.register(scanner);
  }

  private void stopListening() {
    if (registration != null) {
      registration.unregister(scanner);
      registration = null;
      stopWorker();
    }
  }

  synchronized void bind(LoRaPortRegistration source, SerialPort available) {
    if (registration != source || available == boundPort) {
      return;
    }
    stopWorker();
    boundPort = available;
    LOGGER.log(ServerLogMessages.LORA_PORT_FOUND, getName(), available.getSystemPortName(), available.getSerialNumber());
    endpoints.forEach(this::logMatch);
    // Provisioning and joining may block. Never run them on the shared scanner thread.
    worker = Executors.newSingleThreadScheduledExecutor(Thread.ofVirtual().name("lora-" + getName()).factory());
    worker.execute(() -> openModem(true));
  }

  private void logMatch(LoRaEndPoint endpoint) {
    String networkId = String.format(Locale.ROOT, "0x%04X", endpoint.networkId());
    LOGGER.log(ServerLogMessages.LORA_ENDPOINT_MATCH, boundPort.getSystemPortName(), endpoint.getConfig().getName(), getName(), endpoint.node(), networkId);
  }

  synchronized void unbind(LoRaPortRegistration source, SerialPort removed) {
    if (source == registration && removed == boundPort) {
      stopWorker();
    }
  }

  private void stopWorker() {
    if (worker != null) {
      worker.shutdownNow();
      synchronized (lifecycle) {
        disconnect();
        boundPort = null;
        worker = null;
        transition(State.DISCONNECTED);
      }
    }
  }

  synchronized void attach(LoRaEndPoint endpoint) {
    if (!endpoints.addIfAbsent(endpoint)) {
      return;
    }
    endpoint.registerManagement();
    if (registration == null) {
      mbean = JMXManager.getInstance().register(this, List.of("loRaDevice=" + ObjectName.quote(getName())));
      listen();
    } else if (boundPort != null) {
      logMatch(endpoint);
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
      stopListening();
    }
  }

  /** Serialise explicit joins with initialisation, retries and port removal. */
  @Override
  public synchronized boolean requestJoin() {
    LoRaConnection current = connection;
    if (worker == null || config.getMode() != WorkMode.LORAWAN || current == null || !current.beginJoin()) {
      return false;
    }
    worker.execute(() -> {
      synchronized (lifecycle) {
        if (connection != current || current.isDisconnected() || endpoints.isEmpty()) {
          return;
        }
        try {
          current.join();
          current.activate();
        } catch (IOException | RuntimeException failure) {
          logFailure("join", failure);
        }
      }
    });
    return true;
  }

  private void openModem(boolean initialAttempt) {
    synchronized (lifecycle) {
      if (Thread.currentThread().isInterrupted() || boundPort == null) {
        return;
      }
      disconnect();
      transition(State.CONNECTING);
      try {
        connect(boundPort);
        if (connectedBefore) {
          recoveries.increment();
        }
        connectedBefore = true;
      } catch (IOException | RuntimeException failure) {
        if (!Thread.currentThread().isInterrupted()) {
          logFailure(operation, failure);
        }
        boolean retry = initialAttempt && ownedPort != null && !worker.isShutdown();
        disconnect();
        transition(State.FAILED);
        if (retry) {
          scheduleRecovery(null);
        }
      }
    }
  }

  // Modem errors can occur while the same USB port is still present.
  void recover(LoRaConnection failed, String reason) {
    if (connection != failed || worker.isShutdown()) {
      return;
    }
    transition(State.FAILED);
    LOGGER.log(ServerLogMessages.LORA_RECOVERY, getName(), reason);
    scheduleRecovery(failed);
  }

  private void scheduleRecovery(LoRaConnection failed) {
    try {
      worker.schedule(() -> {
        if (connection == failed) {
          openModem(false);
        }
      }, 5, TimeUnit.SECONDS);
    } catch (RejectedExecutionException closing) {
      if (!worker.isShutdown()) {
        throw closing;
      }
    }
  }

  private void logFailure(String action, Throwable failure) {
    Throwable cause = failure;
    while (cause.getCause() != null && (cause instanceof IOException || cause instanceof ExecutionException || cause instanceof CompletionException)) {
      cause = cause.getCause();
    }
    String detail = cause.getMessage();
    if (detail == null || detail.isBlank()) {
      detail = "No detail";
    } else if (PRIVATE_DETAIL.matcher(detail).find()) {
      detail = "Detail withheld";
    }
    LOGGER.log(ServerLogMessages.LORA_LINK_FAILURE, getName(), action, cause.getClass().getSimpleName(), detail);
  }

  private void connect(SerialPort found) throws IOException {
    operation = "check port ownership";
    synchronized (found) {
      if (found.isOpen()) {
        throw new IOException("Serial port already in use");
      }
      operation = "configure serial port";
      SerialEndPoint.configure(found, config.getSerialDevice());
      operation = "open serial port";
      if (!found.openPort()) {
        throw new IOException("Cannot open LoRa serial port");
      }
      ownedPort = found;
    }
    LOGGER.log(ServerLogMessages.LORA_PORT_BOUND, getName(), found.getSystemPortName(), config.getSerialDevice().getBaudRate());
    resetJoinState();
    operation = "create modem link";
    LoRaLink link = factory.create(LoRaModemConfig.linkRequest(config), found);
    LoRaConnection next = new LoRaConnection(this, link, config.getMode());
    connection = next;
    link.addListener(next);
    transition(State.CONFIGURING);
    operation = "read capabilities";
    Capabilities capabilities = await(link.getCapabilities());
    Integer limit = capabilities.getMaxPayloadBytes();
    if (limit != null) {
      if (limit <= LoRaPacket.OVERHEAD) {
        throw new IOException("LoRa modem cannot carry a MAPS datagram");
      }
      next.setMtu(Math.min(limit, LoRaPacket.MTU));
    }
    if (config.getMode() == WorkMode.P2P) {
      operation = "configure P2P";
      await(link.configureP2P(LoRaModemConfig.p2p(config.getP2p())));
      operation = "start reception";
      await(link.startReceive(null)); // continuous receive
    } else {
      operation = "configure LoRaWAN";
      await(link.configureLoRaWan(LoRaModemConfig.loRaWan(config.getLorawan())));
      if (config.getLorawan().joinOnStartup()) {
        operation = "join LoRaWAN";
        next.join();
      }
    }
    next.activate();
  }

  private void disconnect() {
    LoRaConnection previous = connection;
    if (previous != null) {
      previous.retire();
    }
    connection = null;
    if (joinState != JoinState.FAILED) {
      resetJoinState();
    }
    try {
      if (previous != null) {
        previous.close();
      }
    } catch (RuntimeException failure) {
      logFailure("close", failure);
    } finally {
      if (ownedPort != null) {
        ownedPort.closePort();
        ownedPort = null;
      }
    }
  }

  static <T> T await(CompletableFuture<T> operation) throws IOException {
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
    LoRaConnection current = connection;
    if (!endpoints.contains(endpoint) || current == null || !current.isReady()) {
      throw new IOException("LoRa modem unavailable");
    }
    byte[] bytes = packet.encode();
    if (bytes.length > current.getMtu()) {
      throw new IOException("LoRa datagram exceeds modem capacity");
    }
    try {
      current.send(bytes, fPort, confirmed);
      packetsSent.increment();
      bytesSent.add(bytes.length);
    } catch (IOException | RuntimeException failure) {
      sendFailures.increment();
      logFailure("send", failure);
      for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
        if (cause instanceof TimeoutException || cause instanceof IllegalStateException || (cause != failure && cause instanceof IOException)) {
          current.fail("send");
          break;
        }
      }
      throw failure;
    }
  }

  void queueOverflow() {
    queueOverflows.increment();
  }

  void recordAck(boolean received) {
    if (received) {
      acknowledgements.increment();
    } else {
      ackTimeouts.increment();
    }
    if (state == State.TRANSMITTING) {
      transition(State.READY);
    }
  }

  void updateJoin(JoinState next) {
    if (next == JoinState.FAILED && joinState != next) {
      joinFailures.increment();
    }
    joinState = next;
    if (next == JoinState.JOINING) {
      transition(State.JOINING);
    } else if (next == JoinState.JOINED) {
      transition(State.READY);
    }
  }

  boolean transmitting() {
    return state == State.TRANSMITTING;
  }

  void route(ReceiveEvent event) {
    byte[] frame = event.getPayload();
    LoRaPacket.Result result = LoRaPacket.parse(frame);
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
      }
    }
    if (accepted) {
      packetsReceived.increment();
      bytesReceived.add(frame.length);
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
