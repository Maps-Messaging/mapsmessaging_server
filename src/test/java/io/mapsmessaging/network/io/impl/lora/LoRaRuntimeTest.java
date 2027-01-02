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
import io.mapsmessaging.dto.rest.config.lora.LoRaOtaaConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaP2PConfigDTO;
import io.mapsmessaging.dto.rest.config.lora.LoRaWanConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.config.network.SerialDeviceDTO;
import io.mapsmessaging.dto.rest.config.network.impl.LoRaEndPointConfigDTO;
import io.mapsmessaging.dto.rest.lora.LoRaEndPointConnectionInfoDTO;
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
import io.mapsmessaging.network.io.impl.serial.management.SerialPortListener;
import io.mapsmessaging.network.io.impl.serial.management.SerialPortScanner;
import io.mapsmessaging.network.io.impl.udp.UDPFacadeEndPoint;
import io.mapsmessaging.network.protocol.ProtocolImplFactory;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkDeviceKey;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkProtocol;
import io.mapsmessaging.network.protocol.impl.mavlink.MavlinkProtocolFactory;
import io.mapsmessaging.network.protocol.impl.mqtt_sn.MQTT_SNProtocolFactory;
import io.mapsmessaging.rest.api.impl.lora.LoRaDeviceApi;
import io.mapsmessaging.test.WaitForState;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fazecast.jSerialComm.SerialPort;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.MockedStatic;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.management.ManagementFactory;
import java.net.InetSocketAddress;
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
import java.util.concurrent.CompletionException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import jakarta.ws.rs.core.Response;
import javax.management.MBeanServer;
import javax.management.ObjectName;
import javax.management.openmbean.CompositeData;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LoRaRuntimeTest {
  private final SerialPort port = mock(SerialPort.class);
  private final SerialPortScanner scanner = mock(SerialPortScanner.class);
  private final AtomicReference<SerialPortListener> registration = new AtomicReference<>();
  private SerialPort available = port;
  private final LoRaLinkFactory factory = mock(LoRaLinkFactory.class);
  private final LoRaLink link = mock(LoRaLink.class);
  private final AtomicReference<LoRaListener> listener = new AtomicReference<>();
  private final LoRaDeviceConfigDTO config = new LoRaDeviceConfigDTO();
  private LoRaDevice device = new LoRaDevice(config, factory, scanner);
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
    config.setP2p(new LoRaP2PConfigDTO(915000000, 7, 0, 0, 8, 14));
    when(scanner.add(eq("test"), any())).thenAnswer(call -> {
      registration.set(call.getArgument(1));
      return available;
    });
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

  private void awaitState(String expected) throws IOException {
    WaitForState.waitFor(10, TimeUnit.SECONDS, () -> expected.equals(device.getStatistics().getState()));
    assertEquals(expected, device.getStatistics().getState());
  }

  private void awaitReady() throws IOException {
    awaitState(config.getMode() == WorkMode.P2P ? "RECEIVING" : "READY");
  }

  private LoRaEndPoint endpoint(int node, int network) throws IOException {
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
    boolean alreadyOpen = open.get() && device.getEndpoints().isEmpty();
    device.attach(endpoint);
    if (available != null) {
      if (alreadyOpen) {
        awaitState("FAILED");
      } else {
        awaitReady();
      }
    }
    return endpoint;
  }

  private void deliver(int network, int source, int target, Integer fPort) {
    listener.get().onReceive(ReceiveEvent.builder().workMode(config.getMode()).port(fPort).rssiDbm(-90)
        .payload(new LoRaPacket(network, source, target, data).encode()).build());
  }

  @Test
  void discovers_server_and_both_datagram_protocols() {
    assertTrue(ServiceLoader.load(EndPointServerFactory.class).stream().anyMatch(provider -> provider.type() == LoRaEndPointServerFactory.class));
    for (Class<? extends ProtocolImplFactory> type : List.of(MQTT_SNProtocolFactory.class, MavlinkProtocolFactory.class)) {
      ProtocolImplFactory protocol = ServiceLoader.load(ProtocolImplFactory.class).stream().filter(provider -> provider.type() == type).findFirst().orElseThrow().get();
      assertEquals("udp", protocol.getTransportType());
    }
  }

  @Test
  void shares_one_modem_and_filters_before_dispatch() throws IOException {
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
  void provisions_before_optional_join_and_routes_by_application_port(boolean join) throws IOException {
    configureWan(join);
    verifyWan(join);
  }

  private void configureWan(boolean join) {
    config.setMode(WorkMode.LORAWAN);
    config.setP2p(null);
    config.setLorawan(new LoRaWanConfigDTO(6, "0002", LoRaWanClass.A, false, 0, JoinMode.OTAA, join,
        new LoRaOtaaConfigDTO("0011223344556677", "1122334455667788", "00112233445566778899AABBCCDDEEFF"), null));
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
  void unplug_rebind_and_failed_writes_preserve_ownership_and_packet_position() throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      LoRaListener stale = listener.get();
      registration.get().unbind(port);
      assertFalse(open.get());
      Packet packet = new Packet(ByteBuffer.wrap(data));
      assertThrows(IOException.class, () -> endpoint.sendPacket(packet));
      registration.get().bind(port);
      awaitReady();
      assertTrue(open.get());
      stale.onReceive(ReceiveEvent.builder().workMode(WorkMode.P2P).payload(new LoRaPacket(42, 5, 2, data).encode()).build());
      assertEquals(0, endpoint.info().getIncomingQueueSize());
      when(link.send(any())).thenReturn(CompletableFuture.failedFuture(new IOException()));
      assertThrows(IOException.class, () -> endpoint.sendPacket(packet));
      assertEquals(0, packet.position());
      assertEquals(0, device.getPacketsSent().sum());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void logs_requested_port_discovery_and_each_endpoint_match(boolean bySerial) throws Exception {
    Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(LoRaDevice.class.getPackageName());
    ListAppender<ILoggingEvent> capture = new ListAppender<>();
    capture.start();
    logger.addAppender(capture);
    try {
      when(port.getSystemPortName()).thenReturn("ttyUSB3");
      when(port.getSerialNumber()).thenReturn("RAK123");
      if (bySerial) {
        config.getSerialDevice().setSerialNo("RAK123");
        when(scanner.addBySerial(eq("RAK123"), any())).thenAnswer(call -> {
          registration.set(call.getArgument(1));
          return null;
        });
        available = null;
      }
      try (LoRaEndPoint first = endpoint(2, 0x4D50)) {
        if (bySerial) {
          registration.get().bind(port);
          awaitReady();
          available = port;
        }
        try (LoRaEndPoint second = endpoint(3, 0x4D51)) {
          assertEquals(2, device.getEndpoints().size());
        }
      }
      List<String> messages = capture.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
      assertTrue(messages.contains("LoRa modem radio registering for serial " + (bySerial ? "number RAK123" : "port test")), messages::toString);
      assertTrue(messages.contains("LoRa modem radio found port ttyUSB3 (serial RAK123)"));
      assertTrue(messages.contains("LoRa modem radio opened port ttyUSB3 at 115200 baud"));
      assertTrue(messages.contains("LoRa port ttyUSB3 matched endpoint radio-2 (lora://radio:2/, networkId 0x4D50)"));
      assertTrue(messages.contains("LoRa port ttyUSB3 matched endpoint radio-3 (lora://radio:3/, networkId 0x4D51)"));
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  private static List<Arguments> modemFailures() {
    return List.of(
        Arguments.of(new CompletionException(new IllegalStateException("Missing RAK response for NWM")),
            "create modem link", "IllegalStateException", "Missing RAK response for NWM"),
        Arguments.of(new IOException("Modem disconnected during configuration"), "start reception", "IOException", "Modem disconnected during configuration"),
        Arguments.of(new IOException(new CompletionException(new IllegalStateException("Invalid RAK response for P2P"))),
            "start reception", "IllegalStateException", "Invalid RAK response for P2P"),
        Arguments.of(new IOException(), "start reception", "IOException", "No detail"),
        Arguments.of(new IOException("Invalid RAK response for APPKEY"), "start reception", "IOException", "Invalid RAK response for APPKEY"),
        Arguments.of(new IOException("Unexpected reply 00112233445566778899AABBCCDDEEFF"), "start reception", "IOException", "Detail withheld"),
        Arguments.of(new IOException("AT+APPKEY=00112233445566778899AABBCCDDEEFF"), "start reception", "IOException", "Detail withheld"));
  }

  @ParameterizedTest
  @MethodSource("modemFailures")
  void logs_underlying_modem_failure_without_raw_commands(Throwable failure, String operation, String type, String detail) throws IOException {
    Logger logger = (Logger) org.slf4j.LoggerFactory.getLogger(LoRaDevice.class);
    ListAppender<ILoggingEvent> capture = new ListAppender<>();
    capture.start();
    logger.addAppender(capture);
    available = null;
    if (failure instanceof CompletionException completion) {
      when(factory.create(any(), same(port))).thenThrow(completion);
    } else {
      when(link.startReceive(null)).thenReturn(CompletableFuture.failedFuture(failure));
    }
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      registration.get().bind(port);
      awaitState("FAILED");
      ILoggingEvent logged = capture.list.stream().filter(event -> event.getFormattedMessage().contains("failed during")).findFirst().orElseThrow();
      assertEquals("LoRa modem radio failed during " + operation + " (" + type + ") " + detail, logged.getFormattedMessage());
      assertNull(logged.getThrowableProxy());
      assertFalse(Arrays.deepToString(logged.getArgumentArray()).contains("00112233445566778899AABBCCDDEEFF"));
    } finally {
      logger.detachAppender(capture);
      capture.stop();
    }
  }

  @Test
  void serial_number_callbacks_share_one_registration_and_ignore_retired_bindings() throws IOException {
    available = null;
    config.getSerialDevice().setSerialNo("modem1");
    ArgumentCaptor<SerialPortListener> callback = ArgumentCaptor.forClass(SerialPortListener.class);
    try (LoRaEndPoint first = endpoint(2, 42); LoRaEndPoint second = endpoint(3, 42)) {
      verify(scanner).addBySerial(eq("modem1"), callback.capture());
      verifyNoMoreInteractions(scanner);
      verifyNoInteractions(factory);
      callback.getValue().bind(port);
      callback.getValue().bind(port);
      awaitReady();
      verify(port).openPort();
      callback.getValue().unbind(port);
      assertFalse(open.get());
      callback.getValue().bind(port);
      awaitReady();
      verify(port, times(2)).openPort();
    }
    callback.getValue().bind(port);
    verify(scanner, never()).del(any());
    assertFalse(open.get());
    verify(port, times(2)).openPort();
  }

  @Test
  void ignores_cancelled_listener_without_counting_an_overflow() throws Exception {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      endpoint.register(0, null).get().cancel();
      deliver(42, 7, 2, null);
      assertEquals(0, endpoint.info().getPacketsAccepted());
      assertEquals(0, device.getStatistics().getQueueOverflows());
    }
    verify(scanner).del("test");
  }

  @Test
  void does_not_take_over_an_already_open_port() throws IOException {
    open.set(true);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
    }
    verify(port, never()).closePort();
    verifyNoInteractions(factory);
  }

  @Test
  void datagram_selector_reads_and_drains_queued_replies() throws IOException {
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
  void published_library_exchanges_datagrams_with_simulated_rak_serial_port(boolean wan) throws Exception {
    if (wan) {
      configureWan(true);
    }
    device = new LoRaDevice(config, new DefaultLoRaLinkFactory(), scanner);
    List<String> commands = new CopyOnWriteArrayList<>();
    Map<String, String> settings = wan ? Map.ofEntries(
        Map.entry("NWM", "1"), Map.entry("BAND", "6"), Map.entry("MASK", "0002"), Map.entry("CLASS", "A"),
        Map.entry("ADR", "0"), Map.entry("DR", "0"), Map.entry("NJM", "1"), Map.entry("NJS", "0"),
        Map.entry("DEVEUI", "0011223344556677"), Map.entry("APPEUI", "1122334455667788"), Map.entry("APPKEY", "00112233445566778899AABBCCDDEEFF"))
        : Map.of("NWM", "0", "P2P", "915000000:7:0:0:8:14");
    try (PipedInputStream input = new PipedInputStream(); PipedOutputStream modem = new PipedOutputStream(input)) {
      when(port.getInputStream()).thenReturn(input);
      when(port.getOutputStream()).thenReturn(new ByteArrayOutputStream() {
        @Override
        public synchronized void flush() throws IOException {
          String command = toString(StandardCharsets.US_ASCII).trim();
          reset();
          commands.add(command);
          String reply = "OK\r\n";
          if (command.endsWith("=?")) {
            String setting = command.substring(3, command.length() - 2);
            reply = "AT+" + setting + "=" + settings.get(setting) + "\r\n" + reply;
          } else if (command.startsWith("AT+JOIN=")) {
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
        assertEquals("AT+NWM=?", commands.get(0));
        assertFalse(commands.contains(wan ? "AT+NWM=1" : "AT+NWM=0"));
        if (!wan) {
          assertEquals(List.of("AT+NWM=?", "AT+P2P=?", "AT+PRECV=0", "AT+PRECV=65534"), commands);
        }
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
        assertEquals(0, device.getStatistics().getRecoveries());
        verify(port).openPort();
      }
      assertFalse(open.get());
    }
  }

  @Test
  void closing_last_endpoint_interrupts_outstanding_join() throws IOException {
    configureWan(true);
    when(link.join()).thenReturn(new CompletableFuture<>());
    available = null;
    LoRaEndPoint endpoint = endpoint(2, 42);
    device.detach(endpoint);
    available = port;
    device.attach(endpoint);
    try (endpoint) {
      verify(link, timeout(3000)).join();
    }
    verify(link).close();
    assertFalse(open.get());
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 0x17})
  void mqtt_sn_gateway_discovery_replies_to_sender_on_radio(int type) throws IOException {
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
  void mavlink_receives_unwrapped_heartbeat(@TempDir Path folder) throws Exception {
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
  void server_starts_pauses_resumes_and_releases_the_last_binding() throws IOException {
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
        awaitReady();
        assertEquals(1, device.getEndpoints().size());
        assertTrue(open.get());
        server.deregister();
        assertTrue(device.getEndpoints().isEmpty());
        assertFalse(open.get());
        server.register();
        awaitReady();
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
  void radio_and_endpoint_counters_distinguish_rejected_frames_and_fan_out() throws IOException {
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
  void modem_limit_includes_maps_header_and_checksum() throws IOException {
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

  @Test
  void error_during_send_is_fatal_regardless_of_detail() throws IOException {
    when(link.send(any())).thenAnswer(call -> {
      listener.get().onState(StateEvent.builder().type(StateEventType.ERROR).workMode(WorkMode.P2P).detail("RECEIVE_STOPPED").build());
      return CompletableFuture.completedFuture(null);
    });
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      endpoint.sendPacket(new Packet(ByteBuffer.wrap(data)));
      assertEquals("FAILED", device.getStatistics().getState());
    }
  }

  @ParameterizedTest
  @ValueSource(strings = {"DISCONNECTED", "ERROR", "MODE_CHANGED", "RECEIVE_TIMEOUT"})
  void recovers_even_when_port_stays_open(String event) throws IOException {
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      LoRaListener stale = listener.get();
      state(StateEventType.valueOf(event));
      assertEquals("FAILED", device.getStatistics().getState());
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
      awaitReady();
      stale.onState(StateEvent.builder().type(StateEventType.ERROR).build());
      assertEquals("RECEIVING", device.getStatistics().getState());
      assertEquals(1, device.getStatistics().getRecoveries());
      verify(link, times(2)).startReceive(null);
    }
  }

  @Test
  void command_timeout_reopens_transport() throws IOException {
    when(link.send(any())).thenReturn(CompletableFuture.failedFuture(new java.util.concurrent.TimeoutException()));
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      assertThrows(IOException.class, () -> endpoint.sendPacket(new Packet(ByteBuffer.wrap(data))));
      assertEquals(1, device.getStatistics().getSendFailures());
      awaitReady();
      verify(port, times(2)).openPort();
    }
  }

  @Test
  void manual_join_is_explicit_and_does_not_queue_duplicates() throws Exception {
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
      awaitReady();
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
      awaitReady();
      verify(link).join();
      assertEquals(1, device.getStatistics().getJoinFailures());
      assertEquals("UNKNOWN", device.getStatistics().getJoinState());
    }
    assertFalse(device.requestJoin());
  }

  @Test
  void management_beans_follow_the_last_binding() throws Exception {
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
  void mavlink_outbound_uses_the_peer_from_the_received_datagram() throws Exception {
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
  void reconfigures_one_shared_radio_without_replacing_logical_endpoints() throws Exception {
    try (LoRaEndPoint first = endpoint(2, 42); LoRaEndPoint second = endpoint(3, 42)) {
      LoRaDeviceConfigDTO next = new LoRaDeviceConfigDTO();
      next.setName(config.getName());
      next.setSerialDevice(config.getSerialDevice());
      next.setMode(config.getMode());
      next.setProvider(config.getProvider());
      next.setP2p(new LoRaP2PConfigDTO(916000000, 7, 0, 0, 8, 14));
      device.reconfigure(next);
      awaitReady();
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
  void late_send_failure_cannot_reset_a_reconfigured_modem() throws Exception {
    CompletableFuture<Void> pending = new CompletableFuture<>();
    when(link.send(any())).thenReturn(pending);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      SerialPortListener original = registration.get();
      Packet packet = new Packet(ByteBuffer.wrap(data));
      CompletableFuture<Void> result = CompletableFuture.runAsync(() -> assertThrows(IOException.class, () -> endpoint.sendPacket(packet)));
      try {
        verify(link, timeout(3000)).send(any());
        LoRaDeviceConfigDTO replacement = new LoRaDeviceConfigDTO();
        replacement.setName(config.getName());
        replacement.setProvider(config.getProvider());
        replacement.setMode(WorkMode.P2P);
        replacement.setSerialDevice(config.getSerialDevice());
        replacement.setP2p(new LoRaP2PConfigDTO(916000000, 7, 0, 0, 8, 14));
        device.reconfigure(replacement);
        awaitReady();
        original.unbind(port);
      } finally {
        pending.completeExceptionally(new IOException("late failure"));
      }
      result.get(3, TimeUnit.SECONDS);
      assertEquals(0, packet.position());
      assertEquals("RECEIVING", device.getStatistics().getState());
      assertTrue(open.get());
      verify(scanner, times(2)).add(eq("test"), any());
      verify(port, times(2)).openPort();
    }
  }

  @Test
  void physical_updates_preserve_the_startup_inventory() {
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
  void delivery_options_apply_without_changing_the_binding() throws Exception {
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
        awaitReady();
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
  void rest_separates_networks_and_exposes_manual_join() throws Exception {
    configureWan(false);
    LoRaDeviceApi api = new LoRaDeviceApi() {
      @Override
      protected void hasAccess(String resource) {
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
  void failed_automatic_join_is_retried_after_reconnect() throws IOException {
    configureWan(true);
    try (LoRaEndPoint endpoint = endpoint(2, 42)) {
      state(StateEventType.JOIN_FAILED);
      assertEquals("FAILED", device.getStatistics().getJoinState());
      awaitReady();
      verify(link, times(2)).join();
      assertEquals("JOINED", device.getStatistics().getJoinState());
      deliver(42, 7, 2, 22);
      assertEquals(1, device.getStatistics().getPortMismatches());
      assertEquals(0, endpoint.info().getIncomingQueueSize());
    }
  }
}
