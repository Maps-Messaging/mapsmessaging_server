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

import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.dto.rest.lora.LoRaEndPointConnectionInfoDTO;
import io.mapsmessaging.dto.rest.lora.LoRaEndPointInfoDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.lora.api.ReceiveEvent;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.EndPointServerStatus;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.Selectable;
import io.mapsmessaging.utilities.admin.JMXManager;

import javax.management.ObjectInstance;
import javax.management.ObjectName;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.SocketAddress;
import java.nio.ByteBuffer;
import java.nio.channels.ClosedChannelException;
import java.nio.channels.SelectableChannel;
import java.nio.channels.SelectionKey;
import java.nio.channels.Selector;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.LongAdder;

public final class LoRaEndPoint extends EndPoint implements LoRaEndPointMXBean {
  private ObjectInstance mbean;
  private final LoRaDevice device;
  private record Delivery(int fPort, boolean confirmed) {}
  private final int networkId;
  private volatile Delivery delivery;
  private final int node;
  private final ArrayBlockingQueue<LoRaPacket> incoming = new ArrayBlockingQueue<>(256);
  private final Map<Integer, LoRaEndPointConnectionInfoDTO> peers = new ConcurrentHashMap<>();
  private volatile Integer lastRssi;
  private volatile Integer lastSnr;
  private volatile Integer dataRate;
  private final LongAdder overflows = new LongAdder();
  private final LongAdder accepted = new LongAdder();
  private final LongAdder sent = new LongAdder();
  private final RadioKey key = new RadioKey();
  private final ExecutorService worker;
  private Selectable task;
  private boolean scheduled;

  LoRaEndPoint(long id, EndPointServerStatus server, LoRaDevice device, List<String> parent) {
    this(id, server, device, parent, ((LoRaEndPointConfigDTO) server.getConfig().getEndPointConfig()).getNetworkId());
  }

  LoRaEndPoint(long id, EndPointServerStatus server, LoRaDevice device, List<String> parent, int networkId) {
    super(id, server);
    this.device = device;
    node = server.getUrl().getPort();
    this.networkId = networkId;
    LoRaEndPointConfigDTO settings = (LoRaEndPointConfigDTO) server.getConfig().getEndPointConfig();
    configureDelivery(settings.getFPort(), settings.isConfirmed());
    name = "lora_" + device.getName() + "_" + networkId + "_" + node;
    jmxParentPath = parent;
    worker = Executors.newSingleThreadExecutor(Thread.ofVirtual().name(name).factory());
  }

  void registerManagement() {
    mbean = JMXManager.getInstance().register(this, List.of("loRaDevice=" + ObjectName.quote(device.getName()), "networkId=" + networkId(), "node=" + node));
  }

  void unregisterManagement() {
    JMXManager.getInstance().unregister(mbean);
    mbean = null;
  }

  @Override
  public LoRaEndPointInfoDTO getStatistics() {
    return info();
  }

  public int networkId() {
    return networkId;
  }

  public int node() {
    return node;
  }

  void configureDelivery(int fPort, boolean confirmed) {
    delivery = new Delivery(fPort, confirmed);
  }

  int getFPort() {
    return delivery.fPort();
  }

  synchronized boolean receive(LoRaPacket packet, ReceiveEvent event) {
    if (!key.isValid() || !packet.matches(networkId, node)) {
      return false;
    }
    if (!incoming.offer(packet)) {
      overflows.increment();
      logger.log(ServerLogMessages.LORA_QUEUE_FULL, name);
      return false;
    }
    accepted.increment();
    lastRssi = event.getRssiDbm();
    lastSnr = event.getSnrDb();
    dataRate = event.getDataRate();
    peers.compute(packet.source(), (source, previous) -> {
      LoRaEndPointConnectionInfoDTO info = new LoRaEndPointConnectionInfoDTO();
      info.setRemoteNodeId(source);
      info.setReceivedPackets(previous == null ? 1 : previous.getReceivedPackets() + 1);
      info.setLastWriteTime(previous == null ? 0 : previous.getLastWriteTime());
      info.setLastReadTime(System.currentTimeMillis());
      info.setRssi(lastRssi);
      info.setNetworkId(networkId());
      info.setSnrDb(lastSnr);
      info.setDataRate(dataRate);
      return info;
    });
    schedule();
    return true;
  }

  // Datagram protocol sessions use InetSocketAddress as their peer key. No IP socket is opened.
  private InetSocketAddress peer(int address) {
    return new InetSocketAddress("127." + (networkId >>> 8) + "." + (networkId & 255) + "." + address, address);
  }

  @Override
  public int readPacket(Packet packet) throws IOException {
    LoRaPacket next = incoming.poll();
    if (next == null) {
      return 0;
    }
    byte[] payload = next.payload();
    if (payload.length > packet.getRawBuffer().remaining()) {
      throw new IOException("LoRa receive buffer too small");
    }
    packet.setFromAddress(peer(next.source()));
    packet.put(payload);
    updateReadBytes(payload.length);
    return payload.length;
  }

  @Override
  public int sendPacket(Packet packet) throws IOException {
    if (!key.isValid()) {
      throw new ClosedChannelException();
    }
    SocketAddress target = packet.getFromAddress();
    int destination = LoRaPacket.BROADCAST;
    if (target != null) {
      if (!(target instanceof InetSocketAddress address) || address.getPort() < 1 || address.getPort() > LoRaPacket.BROADCAST
          || !peer(address.getPort()).equals(address)) {
        throw new IOException("Invalid LoRa peer");
      }
      destination = address.getPort();
    }
    ByteBuffer buffer = packet.getRawBuffer();
    if (!buffer.hasRemaining() || buffer.remaining() > device.maxPayload()) {
      throw new IOException("Invalid LoRa payload length");
    }
    byte[] bytes = new byte[buffer.remaining()];
    buffer.duplicate().get(bytes);
    Delivery current = delivery;
    device.send(this, new LoRaPacket(networkId, node, destination, bytes), current.fPort(), current.confirmed());
    buffer.position(buffer.limit());
    sent.increment();
    updateWriteBytes(bytes.length);
    LoRaEndPointConnectionInfoDTO info = peers.get(destination);
    if (info != null) {
      info.setLastWriteTime(getLastWrite());
    }
    return bytes.length;
  }

  public LoRaEndPointInfoDTO info() {
    LoRaEndPointInfoDTO info = new LoRaEndPointInfoDTO();
    info.setNodeId(node);
    Delivery current = delivery;
    info.setFPort(current.fPort());
    info.setConfirmed(current.confirmed());
    info.setNetworkId(networkId());
    info.setLastSnrDb(lastSnr);
    info.setLastDataRate(dataRate);
    info.setPacketsAccepted(accepted.sum());
    info.setPacketsSent(sent.sum());
    info.setQueueOverflows(overflows.sum());
    info.setLastRSSI(lastRssi);
    info.setIncomingQueueSize(incoming.size());
    info.setConnectionSize(peers.size());
    info.setLastRead(getLastRead());
    info.setLastWrite(getLastWrite());
    return info;
  }

  public List<LoRaEndPointConnectionInfoDTO> connections() {
    return List.copyOf(peers.values());
  }

  @Override
  public synchronized FutureTask<SelectionKey> register(int ops, Selectable runner) throws ClosedChannelException {
    if (!key.isValid()) {
      throw new ClosedChannelException();
    }
    task = runner;
    key.interestOps(ops);
    schedule();
    FutureTask<SelectionKey> result = new FutureTask<>(() -> key);
    result.run();
    return result;
  }

  @Override
  public synchronized FutureTask<SelectionKey> deregister(int ops) throws ClosedChannelException {
    return register(key.interestOps() & ~ops, task);
  }

  private synchronized void schedule() {
    if (!scheduled && key.isValid() && task != null && key.readyOps() != 0) {
      scheduled = true;
      worker.execute(this::dispatch);
    }
  }

  private void dispatch() {
    Selectable runner;
    int ready;
    synchronized (this) {
      runner = task;
      ready = key.readyOps();
    }
    try {
      if (key.isValid() && ready != 0) {
        runner.selected(runner, null, ready);
      }
    } finally {
      synchronized (this) {
        scheduled = false;
        schedule();
      }
    }
  }

  @Override
  public void executeOnSelector(Runnable callback) {
    worker.execute(callback);
  }

  @Override
  public void close() throws IOException {
    synchronized (this) {
      if (worker.isShutdown()) {
        return;
      }
      key.cancel();
      worker.shutdownNow();
      incoming.clear();
    }
    device.detach(this);
    super.close();
  }

  @Override
  public String getProtocol() {
    return "lora";
  }

  @Override
  public boolean isUDP() {
    return true;
  }

  @Override
  public String getAuthenticationConfig() {
    return getConfig().getAuthenticationRealm();
  }

  @Override
  protected Logger createLogger() {
    return LoggerFactory.getLogger(LoRaEndPoint.class);
  }

  @Override
  public String getRemoteSocketAddress() {
    return server.getUrl().toString();
  }

  // SelectorTask expects a key so it can withdraw write interest once its outbound queue drains.
  private final class RadioKey extends SelectionKey {
    private volatile boolean valid = true;
    private volatile int interests;

    @Override public SelectableChannel channel() { return null; }
    @Override public Selector selector() { return null; }
    @Override public boolean isValid() { return valid; }
    @Override public void cancel() { valid = false; }
    @Override public int interestOps() { return interests; }
    @Override public SelectionKey interestOps(int ops) {
      interests = ops;
      return this;
    }
    @Override public int readyOps() {
      return interests & (incoming.isEmpty() ? OP_WRITE : OP_READ | OP_WRITE);
    }
  }
}
