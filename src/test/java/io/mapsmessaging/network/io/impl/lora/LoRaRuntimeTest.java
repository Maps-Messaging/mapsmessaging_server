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
import io.mapsmessaging.MessageDaemon;
import io.mapsmessaging.api.MessageEvent;
import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.SubscribedEventManager;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.config.LoRaDeviceManagerConfig;
import io.mapsmessaging.config.NetworkManagerConfig;
import io.mapsmessaging.config.network.EndPointServerConfig;
import io.mapsmessaging.config.protocol.impl.MavlinkConfig;
import io.mapsmessaging.config.protocol.impl.MqttSnConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.lora.LoRaDeviceConfigDTO;
import io.mapsmessaging.dto.rest.lora.LoRaEndPointConnectionInfoDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.lora.DefaultLoRaLinkFactory;
import io.mapsmessaging.lora.LoRaLinkFactory;
import io.mapsmessaging.lora.api.Capabilities;
import io.mapsmessaging.lora.api.JoinMode;
import io.mapsmessaging.lora.api.LoRaLink;
import io.mapsmessaging.lora.api.LoRaListener;
import io.mapsmessaging.lora.api.LoRaWanClass;
import io.mapsmessaging.lora.api.ReceiveEvent;
import io.mapsmessaging.lora.api.SendRequest;
import io.mapsmessaging.lora.api.StateEvent;
import io.mapsmessaging.lora.api.StateEventType;
import io.mapsmessaging.lora.api.WorkMode;
import io.mapsmessaging.lora.dto.LoRaLinkProviderType;
import io.mapsmessaging.network.LoRaEndPointURL;
import io.mapsmessaging.network.io.EndPointServer;
import io.mapsmessaging.network.io.EndPointServerFactory;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.ServerPacket;
import io.mapsmessaging.network.io.impl.SelectorCallback;
import io.mapsmessaging.network.io.impl.SelectorTask;
import io.mapsmessaging.network.protocol.ProtocolImplFactory;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkProtocolFactory;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkProtocol;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkDeviceKey;
import io.mapsmessaging.network.io.impl.udp.UDPFacadeEndPoint;
import io.mapsmessaging.network.protocol.impl.mqtt_sn.MQTT_SNProtocolFactory;
import io.mapsmessaging.rest.api.impl.lora.LoRaDeviceApi;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import javax.management.ObjectName;
import javax.management.MBeanServer;
import javax.management.openmbean.CompositeData;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.nio.ByteBuffer;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoRaRuntimeTest {
  private final SerialPort port = mock(SerialPort.class);
  private final AtomicReference<SerialPort> available = new AtomicReference<>(port);
  private final LoRaLinkFactory factory = mock(LoRaLinkFactory.class);
  private final LoRaLink link = mock(LoRaLink.class);
  private final AtomicReference<LoRaListener> listener = new AtomicReference<>();
  private final LoRaDeviceConfigDTO config = new LoRaDeviceConfigDTO();
  private LoRaDevice device = new LoRaDevice(config, factory, available::get);
  private final AtomicBoolean open = new AtomicBoolean();
  private final byte[] data = {3, 1, 2};

  LoRaRuntimeTest() {
    SerialDeviceDTO serial = new SerialDeviceDTO();
    serial.setPort("test");
    serial.setBaudRate(115200);
    serial.setDataBits(8);
    serial.setParity("N");
    serial.setStopBits(1);
    config.setSerialDevice(serial);
    config.setName("radio");
    config.setProvider(LoRaLinkProviderType.RAK_AT);
    config.setMode(WorkMode.P2P);
    config.setP2p(new LoRaDeviceConfigDTO.P2P(915000000, 7, 0, 0, 8, 14));
    when(port.isOpen()).thenAnswer(call -> open.get());
    when(port.openPort()).thenAnswer(call -> open.compareAndSet(false, true));
    when(port.closePort()).thenAnswer(call -> open.compareAndSet(true, false));
    when(factory.create(any(), same(port))).thenReturn(link);
    doAnswer(call -> {
      listener.set(call.getArgument(0));
      return null;
    }).when(link).addListener(any());
    when(link.getCapabilities()).thenReturn(CompletableFuture.completedFuture(Capabilities.builder().build()));
    when(link.configureP2P(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(link.startReceive(null)).thenReturn(CompletableFuture.completedFuture(null));
    when(link.configureLoRaWan(any())).thenReturn(CompletableFuture.completedFuture(null));
    when(link.join()).thenReturn(CompletableFuture.completedFuture(null));
    when(link.send(any())).thenReturn(CompletableFuture.completedFuture(null));
  }

  private LoRaEndPoint endpoint(int node, int network) {
    LoRaEndPointConfigDTO settings = new LoRaEndPointConfigDTO();
    settings.setNetworkId(network);
    settings.setFPort(10);
    settings.setConfirmed(true);
    settings.setServerReadBufferSize(498);
    settings.setServerWriteBufferSize(498);
    EndPointServerConfigDTO serverConfig = new EndPointServerConfigDTO();
    serverConfig.setName("radio-" + node);
    serverConfig.setEndPointConfig(settings);
    EndPointServer server = mock(EndPointServer.class);
    when(server.getUrl()).thenReturn(new LoRaEndPointURL("lora://radio:" + node + "/"));
    when(server.getConfig()).thenReturn(serverConfig);
    LoRaEndPoint endpoint = new LoRaEndPoint(node, server, device, List.of());
    device.attach(endpoint);
    device.refresh();
    return endpoint;
  }

  private void deliver(int network, int source, int target, Integer fPort) {
    listener.get().onReceive(ReceiveEvent.builder().workMode(config.getMode()).port(fPort).rssiDbm(-90)
        .payload(new LoRaPacket(network, source, target, data).encode()).build());
  }

  @Test
  void discoversServerAndBothDatagramProtocols() {
    assertTrue(ServiceLoader.load(EndPointServerFactory.class).stream().anyMatch(provider -> provider.type() == LoRaEndPointServerFactory.class));
    for (Class<? extends ProtocolImplFactory> type : List.of(MQTT_SNProtocolFactory.class, MavlinkProtocolFactory.class)) {
      ProtocolImplFactory protocol = ServiceLoader.load(ProtocolImplFactory.class).stream().filter(provider -> provider.type() == type).findFirst().orElseThrow().get();
      assertEquals("udp", protocol.getTransportType());
    }
  }

  @Test
  void sharesOneModemAndFiltersBeforeDispatch() throws IOException {
    try (LoRaEndPoint first = endpoint(2, 0x4d50)) {
      try (LoRaEndPoint second = endpoint(3, 0x4d50); LoRaEndPoint other = endpoint(2, 0x4d51)) {
        verify(port).openPort();
        verify(link).configureP2P(any());
        verify(link).startReceive(null);
        verify(link, never()).join();
        deliver(0x4d50, 5, 2, null);
        deliver(0x4d50, 5, 255, null);
        deliver(0x4d50, 2, 2, null);
        deliver(0x4d52, 5, 2, null);
        listener.get().onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new byte[10]).build());
        assertEquals(2, first.info().getIncomingQueueSize());
        assertEquals(1, second.info().getIncomingQueueSize());
        assertEquals(0, other.info().getIncomingQueueSize());
        assertEquals(2, device.getPacketsReceived().sum());
        assertEquals(18, device.getBytesReceived().sum());
        assertEquals(-90, first.info().getLastRSSI());
        Packet packet = new Packet(32, false);
        assertEquals(3, first.readPacket(packet));
        packet.flip();
        assertEquals(3, first.sendPacket(packet));
        assertEquals(0, packet.getRawBuffer().remaining());
        ArgumentCaptor<SendRequest> sent = ArgumentCaptor.forClass(SendRequest.class);
        verify(link).send(sent.capture());
        assertNull(sent.getValue().getPort());
        assertFalse(sent.getValue().isConfirmed());
        assertArrayEquals(new LoRaPacket(0x4d50, 2, 5, data).encode(), sent.getValue().getPayload());
      }
      assertTrue(open.get());
    }
    InOrder order = inOrder(link, port);
    order.verify(link).removeListener(any());
    order.verify(link).close();
    order.verify(port).closePort();
  }

  @ParameterizedTest
  @ValueSource(booleans = {true, false})
  void provisionsBeforeOptionalJoinAndRoutesByApplicationPort(boolean join) throws IOException {
    configureWan(join);
    verifyWan(join);
  }

  private void configureWan(boolean join) {
    config.setMode(WorkMode.LORAWAN);
    config.setP2p(null);
    config.setLorawan(new LoRaDeviceConfigDTO.LoRaWan(6, "0002", LoRaWanClass.A, false, 0, JoinMode.OTAA, join,
        new LoRaDeviceConfigDTO.Otaa("0011223344556677", "1122334455667788", "00112233445566778899AABBCCDDEEFF"), null));
  }

  private void verifyWan(boolean join) throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      InOrder order = inOrder(link);
      order.verify(link).configureLoRaWan(any());
      if (join) {
        order.verify(link).join();
      } else {
        verify(link, never()).join();
      }
      verify(link, never()).startReceive(any());
      deliver(42, 8, 2, null);
      deliver(42, 8, 2, 11);
      deliver(42, 8, 2, 10);
      assertEquals(1, endpoint.info().getIncomingQueueSize());
      endpoint.sendPacket(new Packet(ByteBuffer.wrap(data)));
      ArgumentCaptor<SendRequest> sent = ArgumentCaptor.forClass(SendRequest.class);
      verify(link).send(sent.capture());
      assertEquals(10, sent.getValue().getPort());
      assertTrue(sent.getValue().isConfirmed());
      assertEquals(255, LoRaPacket.decode(sent.getValue().getPayload()).destination());
    }
  }

  @Test
  void unplugRebindAndFailedWritesPreserveOwnershipAndPacketPosition() throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      LoRaListener stale = listener.get();
      available.set(null);
      device.refresh();
      assertFalse(open.get());
      Packet packet = new Packet(ByteBuffer.wrap(data));
      assertThrows(IOException.class, () -> endpoint.sendPacket(packet));
      available.set(port);
      device.refresh();
      assertTrue(open.get());
      stale.onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new LoRaPacket(42, 5, 2, data).encode()).build());
      assertEquals(0, endpoint.info().getIncomingQueueSize());
      when(link.send(any())).thenReturn(CompletableFuture.failedFuture(new IOException()));
      assertThrows(IOException.class, () -> endpoint.sendPacket(packet));
      assertEquals(0, packet.position());
      assertEquals(0, device.getPacketsSent().sum());
    }
  }

  @Test
  void doesNotTakeOverAnAlreadyOpenPort() throws IOException {
    open.set(true);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
    }
    verify(port, never()).closePort();
    verifyNoInteractions(factory);
  }

  @Test
  void datagramSelectorReadsAndDrainsQueuedReplies() throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      SelectorCallback callback = mock(SelectorCallback.class);
      when(callback.getEndPoint()).thenReturn(endpoint);
      when(callback.getName()).thenReturn("test");
      when(callback.getSessionId()).thenReturn("session");
      when(callback.getVersion()).thenReturn("1");
      SelectorTask task = new SelectorTask(callback, endpoint.getConfig().getEndPointConfig(), endpoint.isUDP());
      task.register(SelectionKey.OP_READ);
      deliver(42, 7, 2, null);
      ArgumentCaptor<Packet> received = ArgumentCaptor.forClass(Packet.class);
      verify(callback, timeout(3000)).processPacket(received.capture());
      assertEquals(3, received.getValue().getRawBuffer().remaining());
      ServerPacket frame = mock(ServerPacket.class, CALLS_REAL_METHODS);
      when(frame.getFromAddress()).thenReturn(received.getValue().getFromAddress());
      doAnswer(call -> {
        call.<Packet>getArgument(0).put(data);
        return data.length;
      }).when(frame).packFrame(any());
      task.push(frame);
      task.push(frame);
      verify(frame, timeout(3000).times(2)).complete();
      assertEquals(2, device.getPacketsSent().sum());
      task.close();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void publishedLibraryExchangesDatagramsWithSimulatedRakSerialPort(boolean wan) throws Exception {
    if (wan) {
      configureWan(true);
    }
    device = new LoRaDevice(config, new DefaultLoRaLinkFactory(), available::get);
    List<String> commands = new CopyOnWriteArrayList<>();
    try (PipedInputStream input = new PipedInputStream(); PipedOutputStream modem = new PipedOutputStream(input)) {
      when(port.getInputStream()).thenReturn(input);
      when(port.getOutputStream()).thenReturn(new ByteArrayOutputStream() {
        @Override
        public synchronized void flush() throws IOException {
          String command = toString(StandardCharsets.US_ASCII).trim();
          reset();
          commands.add(command);
          String reply = "OK\r\n";
          if (command.startsWith("AT+JOIN=")) {
            reply += "+EVT:JOINED\r\n";
          } else if (command.startsWith("AT+PSEND=")) {
            reply += "+EVT:TXP2P DONE\r\n";
          } else if (command.startsWith("AT+SEND=")) {
            reply += "+EVT:SEND CONFIRMED OK\r\n";
          }
          modem.write(reply.getBytes(StandardCharsets.US_ASCII));
          modem.flush();
        }
      });
      try (LoRaEndPoint endpoint = endpoint(2, 0x4d50)) {
        assertTrue(open.get());
        assertTrue(commands.contains(wan ? "AT+NWM=1" : "AT+NWM=0"));
        assertTrue(commands.stream().anyMatch(command -> command.startsWith(wan ? "AT+JOIN=" : "AT+PRECV=65534")));
        String prefix = wan ? "+EVT:RX_1:-90:7:UNICAST:10:" : "+EVT:RXP2P:-90:7:";
        String hex = HexFormat.of().formatHex(new LoRaPacket(0x4d50, 7, 2, data).encode());
        String expected = (wan ? "AT+SEND=10:" : "AT+PSEND=") + HexFormat.of().formatHex(new LoRaPacket(0x4d50, 2, 7, data).encode());
        for (int exchange = 1; exchange <= 2; exchange++) {
          CompletableFuture<Packet> received = new CompletableFuture<>();
          endpoint.register(SelectionKey.OP_READ, (task, selector, ops) -> {
            try {
              Packet packet = new Packet(32, false);
              endpoint.readPacket(packet);
              received.complete(packet);
            } catch (IOException e) {
              received.completeExceptionally(e);
            }
          });
          modem.write((prefix + hex + "\r\n").getBytes(StandardCharsets.US_ASCII));
          modem.flush();
          Packet packet = received.get(3, TimeUnit.SECONDS);
          assertEquals(3, packet.position());
          packet.flip();
          endpoint.sendPacket(packet);
          assertEquals(exchange, commands.stream().filter(expected::equalsIgnoreCase).count());
          assertEquals(wan ? "READY" : "RECEIVING", device.getStatistics().getState());
          assertEquals(wan ? exchange : 0, device.getStatistics().getAcknowledgements());
        }
        verify(port).openPort();
      }
      assertFalse(open.get());
    }
  }

  @Test
  void closingLastEndpointInterruptsOutstandingJoin() throws IOException {
    configureWan(true);
    when(link.join()).thenReturn(new CompletableFuture<>());
    available.set(null);
    LoRaEndPoint endpoint = endpoint(2, 42);
    device.detach(endpoint);
    available.set(port);
    device.attach(endpoint);
    try (endpoint) {
      verify(link, timeout(3000)).join();
    }
    verify(link).close();
    assertFalse(open.get());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 0x17})
  void mqttSnGatewayDiscoveryRepliesToSenderOnRadio(int type) throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      ConfigurationProperties settings = new ConfigurationProperties();
      settings.put("gatewayId", "12");
      settings.put("advertiseGateway", true);
      endpoint.getConfig().setProtocolConfigs(List.of(new MqttSnConfig(settings)));
      MQTT_SNProtocolFactory protocol = new MQTT_SNProtocolFactory();
      try {
        protocol.create(endpoint, new LoRaInterfaceInformation(LoRaPacket.MTU, null));
        byte[] search = {3, (byte) type, 2};
        listener.get().onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new LoRaPacket(42, 7, 255, search).encode()).build());
        ArgumentCaptor<SendRequest> sent = ArgumentCaptor.forClass(SendRequest.class);
        verify(link, timeout(3000)).send(sent.capture());
        LoRaPacket response = LoRaPacket.decode(sent.getValue().getPayload());
        assertEquals(7, response.destination());
        assertEquals(2, response.source());
        assertArrayEquals(new byte[] {3, (byte) (type + 1), 12}, response.payload());
      } finally {
        protocol.closed(endpoint);
      }
    }
  }

  @Test
  void mavlinkReceivesUnwrappedHeartbeat(@TempDir Path folder) throws Exception {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      ConfigurationProperties settings = new ConfigurationProperties();
      settings.put("tlogDirectory", folder.toString());
      // Record the frame without opening a broker session for system 3.
      settings.put("acceptedSources", List.of(Map.of("systemId", 4)));
      endpoint.getConfig().setProtocolConfigs(List.of(new MavlinkConfig(settings)));
      MavlinkProtocolFactory protocol = new MavlinkProtocolFactory();
      byte[] heartbeat = HexFormat.of().parseHex("fe09010301000000000002030004036061");
      try {
        protocol.create(endpoint, new LoRaInterfaceInformation(LoRaPacket.MTU, null));
        listener.get().onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new LoRaPacket(42, 7, 2, heartbeat).encode()).build());
        CompletableFuture<Void> drained = new CompletableFuture<>();
        endpoint.executeOnSelector(() -> drained.complete(null));
        drained.get(3, TimeUnit.SECONDS);
      } finally {
        protocol.closed(endpoint);
      }
      byte[] trace = Files.readAllBytes(folder.resolve(endpoint.getName() + ".tlog"));
      assertArrayEquals(heartbeat, Arrays.copyOfRange(trace, 8, trace.length));
    }
  }

  @Test
  void serverStartsPausesResumesAndReleasesTheLastBinding() throws IOException {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("name", "drones");
    properties.put("url", "lora://radio:2/");
    properties.put("protocol", "mavlink");
    EndPointServerConfig serverConfig = new EndPointServerConfig(properties);
    MessageDaemon daemon = mock(MessageDaemon.class, RETURNS_DEEP_STUBS);
    try (MockedStatic<MessageDaemon> runtime = mockStatic(MessageDaemon.class)) {
      runtime.when(MessageDaemon::getInstance).thenReturn(daemon);
      try (LoRaEndPointServer server = new LoRaEndPointServer(new LoRaEndPointURL(serverConfig.getUrl()), serverConfig, device, new MavlinkProtocolFactory(), List.of())) {
        server.start();
        server.register();
        device.refresh();
        assertEquals(1, device.getEndpoints().size());
        assertTrue(open.get());
        server.deregister();
        assertTrue(device.getEndpoints().isEmpty());
        assertFalse(open.get());
        server.register();
        device.refresh();
        assertTrue(open.get());
      }
      assertFalse(open.get());
      assertTrue(device.getEndpoints().isEmpty());
    }
  }

  private void state(StateEventType type) {
    listener.get().onState(StateEvent.builder().type(type).workMode(config.getMode()).build());
  }

  @Test
  void radioAndEndpointCountersDistinguishRejectedFramesAndFanOut() throws IOException {
    try (LoRaEndPoint first = endpoint(2, 42); LoRaEndPoint second = endpoint(3, 42)) {
      deliver(42, 9, 255, null);
      deliver(41, 9, 255, null);
      deliver(42, 9, 4, null);
      byte[] corrupt = new LoRaPacket(42, 9, 2, data).encode();
      corrupt[5] ^= 1;
      for (byte[] frame : List.of(corrupt, new byte[2])) {
        listener.get().onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(frame).build());
      }
      listener.get().onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new LoRaPacket(42, 9, 2, data).encode())
          .rssiDbm(-87).snrDb(-5).dataRate(3).build());
      assertEquals(2, device.getStatistics().getPacketsReceived());
      assertEquals(1, device.getStatistics().getCrcFailures());
      assertEquals(1, device.getStatistics().getMalformedPackets());
      assertEquals(1, device.getStatistics().getNetworkMismatches());
      assertEquals(1, device.getStatistics().getAddressRejections());
      assertEquals(1, second.info().getPacketsAccepted());
      assertEquals(-5, first.info().getLastSnrDb());
      assertEquals(3, first.connections().getFirst().getDataRate());
      assertEquals(42, first.connections().getFirst().getNetworkId());
      for (int i = 0; i < 255; i++) {
        deliver(42, 9, 2, null);
      }
      assertEquals(1, first.info().getQueueOverflows());
      assertEquals(1, device.getStatistics().getQueueOverflows());
    }
  }

  @Test
  void modemLimitIncludesMapsHeaderAndChecksum() throws IOException {
    when(link.getCapabilities()).thenReturn(CompletableFuture.completedFuture(Capabilities.builder().maxPayloadBytes(51).build()));
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertEquals(45, device.getStatistics().getMaxPayloadBytes());
      assertEquals(45, endpoint.sendPacket(new Packet(ByteBuffer.wrap(new byte[45]))));
      Packet oversized = new Packet(ByteBuffer.wrap(new byte[46]));
      assertThrows(IOException.class, () -> endpoint.sendPacket(oversized));
      assertEquals(0, oversized.position());
      verify(link).send(any());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"DISCONNECTED", "ERROR", "MODE_CHANGED", "RECEIVE_TIMEOUT"})
  void recoversEvenWhenPortStaysOpen(String event) throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      LoRaListener stale = listener.get();
      state(StateEventType.valueOf(event));
      assertEquals("FAILED", device.getStatistics().getState());
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
      device.refresh();
      stale.onState(StateEvent.builder().type(StateEventType.ERROR).build());
      assertEquals("RECEIVING", device.getStatistics().getState());
      assertEquals(1, device.getStatistics().getRecoveries());
      verify(link, times(2)).startReceive(null);
    }
  }

  @Test
  void commandTimeoutReopensTransport() throws IOException {
    when(link.send(any())).thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException()));
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
      assertEquals(1, device.getStatistics().getSendFailures());
      device.refresh();
      verify(port, times(2)).openPort();
    }
  }

  @Test
  void manualJoinIsExplicitAndDoesNotQueueDuplicates() throws Exception {
    configureWan(false);
    CompletableFuture<Void> joined = new CompletableFuture<>();
    when(link.join()).thenReturn(joined);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertEquals("UNKNOWN", device.getStatistics().getJoinState());
      assertTrue(device.requestJoin());
      assertFalse(device.requestJoin());
      verify(link, timeout(3000)).join();
      assertEquals("JOINING", device.getStatistics().getJoinState());
      joined.complete(null);
      device.refresh();
      assertEquals("JOINED", device.getStatistics().getJoinState());
      state(StateEventType.TRANSMIT_STARTED);
      assertEquals("TRANSMITTING", device.getStatistics().getState());
      state(StateEventType.ACK_RECEIVED);
      assertEquals("READY", device.getStatistics().getState());
      state(StateEventType.TRANSMIT_STARTED);
      state(StateEventType.ACK_TIMEOUT);
      assertEquals("READY", device.getStatistics().getState());
      state(StateEventType.TRANSMIT_DONE);
      assertEquals(1, device.getStatistics().getAcknowledgements());
      assertEquals(1, device.getStatistics().getAckTimeouts());
      state(StateEventType.JOIN_FAILED);
      device.refresh();
      verify(link).join();
      assertEquals(1, device.getStatistics().getJoinFailures());
      assertEquals("UNKNOWN", device.getStatistics().getJoinState());
    }
    assertFalse(device.requestJoin());
  }

  @Test
  void managementBeansFollowTheLastBinding() throws Exception {
    MBeanServer server = ManagementFactory.getPlatformMBeanServer();
    ObjectName physical = new ObjectName("io.mapsmessaging:loRaDevice=" + ObjectName.quote("radio"));
    ObjectName logical = new ObjectName(physical + ", networkId=42, node=2");
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertEquals("RECEIVING", ((CompositeData) server.getAttribute(physical, "Statistics")).get("state"));
      assertEquals(42, ((CompositeData) server.getAttribute(logical, "Statistics")).get("networkId"));
      assertFalse(device.requestJoin());
    }
    assertFalse(server.isRegistered(physical));
    assertFalse(server.isRegistered(logical));
  }

  @Test
  void mavlinkOutboundUsesThePeerFromTheReceivedDatagram() throws Exception {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      deliver(42, 7, 2, null);
      Packet incoming = new Packet(32, false);
      endpoint.readPacket(incoming);
      InetSocketAddress peer = (InetSocketAddress) incoming.getFromAddress();
      UDPFacadeEndPoint facade = new UDPFacadeEndPoint(endpoint, peer, endpoint.getServer());
      ConfigurationProperties properties = new ConfigurationProperties();
      properties.put("systemId", 10);
      properties.put("componentId", 1);
      properties.put("dialectName", "common");
      properties.put("heartbeatIntervalSeconds", 0);
      MavlinkConfig mavlink = new MavlinkConfig(properties);
      try (MavlinkProtocol protocol = new MavlinkProtocol(key -> { }, new MavlinkDeviceKey(0, peer, 42), facade, mavlink) {
        @Override
        protected Session buildSession(String name, int expiry) {
          Session session = mock(Session.class);
          when(session.isClosed()).thenReturn(true);
          return session;
        }
      }) {
        Message message = mock(Message.class);
        when(message.getCorrelationData()).thenReturn(("ID#" + facade.getId() + "#" + peer).getBytes(StandardCharsets.UTF_8));
        when(message.getOpaqueData()).thenReturn("""
            {"header":{"version":2,"systemId":7,"componentId":8,"messageId":66,"signed":false,"incompatibilityFlags":0,"compatibilityFlags":0},
             "payload":{"target_system":42,"target_component":1,"req_stream_id":0,"req_message_rate":1,"start_stop":1}}
            """.getBytes(StandardCharsets.UTF_8));
        protocol.sendMessage(new MessageEvent("/outbound", mock(SubscribedEventManager.class), message, () -> { }));
        ArgumentCaptor<SendRequest> sent = ArgumentCaptor.forClass(SendRequest.class);
        verify(link).send(sent.capture());
        LoRaPacket radio = LoRaPacket.decode(sent.getValue().getPayload());
        assertEquals(42, radio.networkId());
        assertEquals(7, radio.destination());
        assertEquals(2, radio.source());
        assertEquals(10, radio.payload()[5]);
        assertEquals(66, radio.payload()[7]);
      }
    }
  }

  @Test
  void reconfiguresOneSharedRadioWithoutReplacingLogicalEndpoints() throws Exception {
    try (LoRaEndPoint first = endpoint(2, 42); LoRaEndPoint second = endpoint(3, 42)) {
      LoRaDeviceConfigDTO next = new LoRaDeviceConfigDTO();
      next.setName(config.getName());
      next.setSerialDevice(config.getSerialDevice());
      next.setMode(config.getMode());
      next.setProvider(config.getProvider());
      next.setP2p(new LoRaDeviceConfigDTO.P2P(916000000, 7, 0, 0, 8, 14));
      device.reconfigure(next);
      device.refresh();
      device.reconfigure(next);
      verify(port, times(2)).openPort();
      verify(port).closePort();
      verify(link).configureP2P(argThat(radio -> radio.getFrequencyHz() == 916000000));
      deliver(42, 9, 255, null);
      assertEquals(1, first.info().getPacketsAccepted());
      assertEquals(1, second.info().getPacketsAccepted());
    }
  }

  @Test
  void physicalUpdatesPreserveTheStartupInventory() {
    LoRaDeviceManagerConfig current = new LoRaDeviceManagerConfig();
    current.getDeviceConfigList().add(config);
    LoRaDeviceManager registry = new LoRaDeviceManager(current);
    LoRaDevice existing = registry.getDevices().getFirst();
    LoRaDeviceManagerConfig next = new LoRaDeviceManagerConfig();
    LoRaDeviceConfigDTO changed = new LoRaDeviceConfigDTO();
    changed.setName(config.getName());
    changed.setSerialDevice(config.getSerialDevice());
    changed.setMode(config.getMode());
    changed.setProvider(config.getProvider());
    changed.setP2p(config.getP2p());
    changed.setEchoSuppression(true);
    next.getDeviceConfigList().add(changed);
    assertTrue(current.update(next));
    assertSame(existing, registry.getDevices().getFirst());
    assertTrue(existing.getConfig().isEchoSuppression());
    assertTrue(current.update(new LoRaDeviceManagerConfig()));
    assertEquals(List.of(existing), registry.getDevices());
  }

  @Test
  void deliveryOptionsApplyWithoutChangingTheBinding() throws Exception {
    configureWan(false);
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("name", "drones");
    properties.put("url", "lora://radio:2/");
    properties.put("protocol", "mavlink");
    EndPointServerConfig initial = new EndPointServerConfig(properties);
    NetworkManagerConfig network = new NetworkManagerConfig();
    network.setEndPointServerConfigList(List.of(initial));
    MessageDaemon daemon = mock(MessageDaemon.class, RETURNS_DEEP_STUBS);
    try (MockedStatic<MessageDaemon> runtime = mockStatic(MessageDaemon.class)) {
      runtime.when(MessageDaemon::getInstance).thenReturn(daemon);
      try (LoRaEndPointServer server = new LoRaEndPointServer(new LoRaEndPointURL(initial.getUrl()), initial, device, new MavlinkProtocolFactory(), List.of())) {
        network.onLoRaUpdate(server::reconfigure);
        server.start();
        server.register();
        device.refresh();
        LoRaEndPoint endpoint = device.getEndpoints().getFirst();
        properties.put("fPort", 21);
        properties.put("confirmed", true);
        assertTrue(network.update(new EndPointServerConfig(properties)));
        properties.put("networkId", "0x1234");
        properties.put("fPort", 22);
        assertTrue(network.update(new EndPointServerConfig(properties)));
        assertEquals(0x4d50, endpoint.networkId());
        endpoint.sendPacket(new Packet(ByteBuffer.wrap(data)));
        verify(link).send(argThat(request -> request.getPort() == 21 && request.isConfirmed()));
        verify(port).openPort();
      }
    }
  }

  @Test
  void restSeparatesNetworksAndExposesManualJoin() throws Exception {
    configureWan(false);
    LoRaDeviceApi api = new LoRaDeviceApi() {
      @Override protected void hasAccess(String resource) {
        assertEquals("lora", resource);
      }
    };
    LoRaDeviceManager registry = mock(LoRaDeviceManager.class);
    when(registry.getDevices()).thenReturn(List.of(device));
    try (MockedStatic<LoRaDeviceManager> devices = mockStatic(LoRaDeviceManager.class);
         LoRaEndPoint first = endpoint(2, 42); LoRaEndPoint second = endpoint(2, 43)) {
      devices.when(LoRaDeviceManager::getInstance).thenReturn(registry);
      deliver(42, 7, 2, 10);
      deliver(43, 8, 2, 10);
      try (Response result = api.getLoRaEndPointConnections("radio", "2", "0x2b")) {
        assertEquals(200, result.getStatus());
        LoRaEndPointConnectionInfoDTO[] peers = (LoRaEndPointConnectionInfoDTO[]) result.getEntity();
        assertEquals(1, peers.length);
        assertEquals(43, peers[0].getNetworkId());
        assertEquals(8, peers[0].getRemoteNodeId());
      }
      assertEquals(400, api.getLoRaEndPointConnections("radio", "2", "-1").getStatus());
      assertEquals(404, api.getLoRaEndPointConnections("radio", "2", "44").getStatus());
      assertEquals(404, api.join("unknown").getStatus());
      assertEquals(202, api.join("radio").getStatus());
      verify(link, timeout(3000)).join();
    }
  }

  @Test
  void failedAutomaticJoinIsRetriedAfterReconnect() throws IOException {
    configureWan(true);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      state(StateEventType.JOIN_FAILED);
      assertEquals("FAILED", device.getStatistics().getJoinState());
      device.refresh();
      verify(link, times(2)).join();
      assertEquals("JOINED", device.getStatistics().getJoinState());
      deliver(42, 7, 2, 22);
      assertEquals(1, device.getStatistics().getPortMismatches());
      assertEquals(0, endpoint.info().getIncomingQueueSize());
    }
  }
}
