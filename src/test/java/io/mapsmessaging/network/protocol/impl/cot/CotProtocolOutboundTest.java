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

package io.mapsmessaging.network.protocol.impl.cot;

import io.mapsmessaging.BuildInfo;
import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.MessageBuilder;
import io.mapsmessaging.api.MessageEvent;
import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.SessionManager;
import io.mapsmessaging.api.SubscribedEventManager;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.CotGatewayIdentityDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.CotProtocolConfigDTO;
import io.mapsmessaging.engine.destination.subscription.SubscriptionContext;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.EndPointStatus;
import io.mapsmessaging.network.io.Packet;
import io.mapsmessaging.network.io.Selectable;
import io.mapsmessaging.utilities.admin.JMXManager;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import java.io.ByteArrayOutputStream;
import java.nio.channels.SelectionKey;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.MockedStatic;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class CotProtocolOutboundTest {

  @Test
  void completion_waits_for_the_entire_xml_write_through_the_shared_selector() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicInteger completions = new AtomicInteger();
      byte[] xml = event("partial", "café");
      byte[] expected = ("<?xml version='1.0' standalone='yes'?>\n" + new String(xml, StandardCharsets.UTF_8)).getBytes(StandardCharsets.UTF_8);
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      AtomicInteger allowance = new AtomicInteger(0);
      when(fixture.endpoint.sendPacket(any())).thenAnswer(invocation -> {
        Packet packet = invocation.getArgument(0);
        int count = Math.min(allowance.get(), packet.available());
        byte[] written = new byte[count];
        packet.get(written);
        wire.writeBytes(written);
        return count;
      });

      fixture.protocol.sendMessage(fixture.delivery(xml, completions::incrementAndGet));
      assertEquals(0, completions.get(), "queueing must not release subscription capacity");
      verify(fixture.endpoint, never()).sendPacket(any());

      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(0, completions.get(), "a blocked socket must retain subscription capacity");
      allowance.set(7);
      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(7, wire.size());
      assertEquals(0, completions.get(), "a partial write must retain subscription capacity");
      allowance.set(Integer.MAX_VALUE);
      fixture.selected(SelectionKey.OP_WRITE);

      assertArrayEquals(expected, wire.toByteArray());
      assertEquals(1, completions.get());
      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(1, completions.get());
    }
  }

  @Test
  void adjacent_large_events_preserve_order_and_complete_once_without_a_callback() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicInteger completions = new AtomicInteger();
      byte[] first = event("first", "payload".repeat(1000));
      byte[] second = event("second", "second");
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      when(fixture.endpoint.sendPacket(any())).thenAnswer(invocation -> {
        Packet packet = invocation.getArgument(0);
        byte[] written = new byte[packet.available()];
        packet.get(written);
        wire.writeBytes(written);
        return written.length;
      });

      fixture.protocol.sendMessage(fixture.delivery(first, completions::incrementAndGet));
      fixture.protocol.sendMessage(fixture.delivery(second, null));
      assertEquals(0, completions.get());
      fixture.selected(SelectionKey.OP_WRITE);

      ByteArrayOutputStream expected = new ByteArrayOutputStream();
      expected.writeBytes("<?xml version='1.0' standalone='yes'?>\n".getBytes(StandardCharsets.UTF_8));
      expected.writeBytes(first);
      expected.writeBytes("<?xml version='1.0' standalone='yes'?>\n".getBytes(StandardCharsets.UTF_8));
      expected.writeBytes(second);
      assertArrayEquals(expected.toByteArray(), wire.toByteArray());
      assertEquals(1, completions.get());
    }
  }

  @Test
  void filtered_event_completes_once_without_a_wire_write() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicInteger completions = new AtomicInteger();
      SubscribedEventManager subscription = mock(SubscribedEventManager.class);
      MessageEvent delivery = new MessageEvent("/cot/out", subscription, null, completions::incrementAndGet);

      fixture.protocol.sendMessage(delivery);

      assertEquals(1, completions.get());
      verify(fixture.endpoint, never()).sendPacket(any());
    }
  }

  @Test
  void invalid_xml_completes_once_without_a_wire_write() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicInteger completions = new AtomicInteger();

      fixture.protocol.sendMessage(fixture.delivery("<invalid/>".getBytes(StandardCharsets.UTF_8), completions::incrementAndGet));

      assertEquals(1, completions.get());
      fixture.selected(SelectionKey.OP_WRITE);
      verify(fixture.endpoint, never()).sendPacket(any());
    }
  }

  @Test
  void write_failure_closes_the_protocol_without_reporting_successful_delivery() throws Exception {
    try (Fixture fixture = new Fixture()) {
      AtomicInteger completions = new AtomicInteger();
      when(fixture.endpoint.sendPacket(any())).thenThrow(new java.io.IOException("write failed"));
      fixture.protocol.sendMessage(fixture.delivery(event("failed", ""), completions::incrementAndGet));

      fixture.selected(SelectionKey.OP_WRITE);

      verify(fixture.endpoint).close();
      verify(fixture.manager).close(fixture.session, false);
      assertEquals(0, completions.get());
    }
  }

  @Test
  void gateway_identification_precedes_application_events_on_each_outbound_connection() throws Exception {
    CotProtocolConfigDTO config = gatewayConfig();
    for (int connection = 0; connection < 2; connection++) {
      try (Fixture fixture = new Fixture(config, true)) {
        ByteArrayOutputStream wire = new ByteArrayOutputStream();
        AtomicInteger allowance = new AtomicInteger(7);
        AtomicInteger completions = new AtomicInteger();
        when(fixture.endpoint.sendPacket(any())).thenAnswer(invocation -> {
          Packet packet = invocation.getArgument(0);
          int count = Math.min(allowance.get(), packet.available());
          byte[] written = new byte[count];
          packet.get(written);
          wire.writeBytes(written);
          return count;
        });
        fixture.protocol.sendMessage(fixture.delivery(event("SURVEY1", ""), completions::incrementAndGet));
        fixture.selected(SelectionKey.OP_WRITE);
        assertEquals(0, completions.get());
        allowance.set(Integer.MAX_VALUE);
        fixture.selected(SelectionKey.OP_WRITE);
        String xml = wire.toString(StandardCharsets.UTF_8);
        assertTrue(xml.contains("uid=\"MAPS-SYD-GATEWAY\""));
        assertTrue(xml.contains("<contact callsign=\"MAPS &amp; SYD\"/>"));
        assertTrue(xml.contains("<takv device=\"Gateway\" platform=\"MapsMessaging\" os=\"Java\" version=\"4.6.0\"/>"));
        assertTrue(xml.contains("uid='SURVEY1'"));
        assertTrue(xml.indexOf("uid=\"MAPS-SYD-GATEWAY\"") < xml.indexOf("uid='SURVEY1'"));
        assertEquals(xml.indexOf("uid=\"MAPS-SYD-GATEWAY\""), xml.lastIndexOf("uid=\"MAPS-SYD-GATEWAY\""));
        assertEquals(1, completions.get());
      }
    }
  }

  @Test
  void gateway_identification_uses_millisecond_timestamps_for_opentak() {
    Instant now = Instant.parse("2026-12-30T05:57:10.439463400Z");
    String xml = new String(CotProtocol.gatewayIdentification(gatewayConfig().getGatewayIdentity(), now), StandardCharsets.UTF_8);
    assertTrue(xml.contains("time=\"2026-12-30T05:57:10.439Z\""));
    assertTrue(xml.contains("start=\"2026-12-30T05:57:10.439Z\""));
    assertTrue(xml.contains("stale=\"2026-12-30T05:57:40.439Z\""));
    assertFalse(xml.contains("439463400"));
  }

  @Test
  void gateway_identification_is_not_sent_on_inbound_or_disabled_connections() throws Exception {
    try (Fixture inbound = new Fixture(gatewayConfig(), false)) {
      inbound.selected(SelectionKey.OP_WRITE);
      verify(inbound.endpoint, never()).sendPacket(any());
      verifyNoInteractions(inbound.scheduler);
    }
    CotProtocolConfigDTO disabled = new CotProtocolConfigDTO();
    disabled.getGatewayIdentity().setEnabled(false);
    try (Fixture outbound = new Fixture(disabled, true)) {
      outbound.selected(SelectionKey.OP_WRITE);
      verify(outbound.endpoint, never()).sendPacket(any());
      verifyNoInteractions(outbound.scheduler);
    }
  }

  @Test
  void unconfigured_outbound_connection_announces_default_build_identity() throws Exception {
    try (Fixture fixture = new Fixture(new CotProtocolConfigDTO(), true)) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      when(fixture.endpoint.sendPacket(any())).thenAnswer(invocation -> {
        Packet packet = invocation.getArgument(0);
        byte[] written = new byte[packet.available()];
        packet.get(written);
        wire.writeBytes(written);
        return written.length;
      });
      fixture.selected(SelectionKey.OP_WRITE);
      String xml = wire.toString(StandardCharsets.UTF_8);
      assertTrue(xml.contains("uid=\"MAPS-TAK-GATEWAY\""));
      assertTrue(xml.contains("<contact callsign=\"MAPS-TAK\"/>"));
      assertTrue(xml.contains("<takv device=\"Gateway\" platform=\"MapsMessaging\" os=\"Java\" version=\"" + BuildInfo.getBuildVersion() + "\"/>"));
    }
  }

  @Test
  void gateway_announcements_refresh_on_the_configured_schedule_and_stop_on_close() throws Exception {
    CotProtocolConfigDTO config = gatewayConfig();
    config.getGatewayIdentity().setAnnouncementIntervalMillis(5000);
    try (Fixture fixture = new Fixture(config, true)) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      captureWrites(fixture, wire);
      ArgumentCaptor<Runnable> refresh = ArgumentCaptor.forClass(Runnable.class);
      verify(fixture.scheduler).scheduleAtFixedRate(refresh.capture(), eq(5000L), eq(5000L), eq(TimeUnit.MILLISECONDS));

      refresh.getValue().run();
      fixture.selected(SelectionKey.OP_WRITE);
      String initial = wire.toString(StandardCharsets.UTF_8);
      assertTrue(initial.contains("uid=\"MAPS-SYD-GATEWAY\""));
      assertEquals(initial.indexOf("MAPS-SYD-GATEWAY"), initial.lastIndexOf("MAPS-SYD-GATEWAY"), "Do not queue a duplicate while an announcement is outstanding");

      wire.reset();
      refresh.getValue().run();
      refresh.getValue().run();
      fixture.selected(SelectionKey.OP_WRITE);
      String refreshed = wire.toString(StandardCharsets.UTF_8);
      assertTrue(refreshed.contains("uid=\"MAPS-SYD-GATEWAY\""));
      assertTrue(refreshed.contains("<contact callsign=\"MAPS &amp; SYD\"/>"));
      assertEquals(refreshed.indexOf("MAPS-SYD-GATEWAY"), refreshed.lastIndexOf("MAPS-SYD-GATEWAY"));

      fixture.protocol.close();
      verify(fixture.announcementFuture).cancel(false);
      clearInvocations(fixture.endpoint);
      refresh.getValue().run();
      fixture.protocol.sendKeepAlive();
      verify(fixture.endpoint, never()).register(anyInt(), any());
    }
  }

  @Test
  void zero_announcement_interval_preserves_initial_gateway_identification_only() throws Exception {
    CotProtocolConfigDTO config = gatewayConfig();
    config.getGatewayIdentity().setAnnouncementIntervalMillis(0);
    try (Fixture fixture = new Fixture(config, true)) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      captureWrites(fixture, wire);
      fixture.selected(SelectionKey.OP_WRITE);
      assertTrue(wire.toString(StandardCharsets.UTF_8).contains("uid=\"MAPS-SYD-GATEWAY\""));
      verifyNoInteractions(fixture.scheduler);
    }
  }

  @Test
  void outbound_keepalive_sends_ping_and_consumes_pong() throws Exception {
    try (Fixture fixture = new Fixture(gatewayConfig(), true)) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      captureWrites(fixture, wire);
      fixture.selected(SelectionKey.OP_WRITE);
      wire.reset();

      assertEquals(30_000L, fixture.protocol.getKeepAliveTaskInterval());
      fixture.protocol.sendKeepAlive();
      fixture.protocol.sendKeepAlive();
      fixture.selected(SelectionKey.OP_WRITE);
      String ping = wire.toString(StandardCharsets.UTF_8);
      assertTrue(ping.contains("type=\"t-x-c-t\""));
      assertTrue(ping.contains("uid=\"MAPS-SYD-GATEWAY\""));
      assertEquals(ping.indexOf("t-x-c-t"), ping.lastIndexOf("t-x-c-t"));
      assertNull(fixture.protocol.getLastPongReceived());

      Destination destination = mock(Destination.class);
      when(fixture.session.findDestination("/tak/cot/inbound", DestinationType.TOPIC)).thenReturn(CompletableFuture.completedFuture(destination));
      fixture.protocol.processPacket(packet(CotProtocol.controlEvent("MAPS-SYD-GATEWAY-pong", CotControlEvent.PONG, Instant.now())));
      assertNotNull(fixture.protocol.getLastPongReceived());
      verify(destination, never()).storeMessage(any(Message.class));
      wire.reset();
      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(0, wire.size(), "Pong must not cause another response");
      fixture.protocol.sendKeepAlive();
      fixture.selected(SelectionKey.OP_WRITE);
      assertTrue(wire.toString(StandardCharsets.UTF_8).contains("type=\"t-x-c-t\""));
    }
  }

  @Test
  void listener_answers_ping_without_publishing_control_events() throws Exception {
    try (Fixture fixture = new Fixture()) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      captureWrites(fixture, wire);
      Destination destination = mock(Destination.class);
      when(fixture.session.findDestination("/tak/cot/inbound", DestinationType.TOPIC)).thenReturn(CompletableFuture.completedFuture(destination));
      fixture.protocol.sendKeepAlive();
      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(0, wire.size(), "Listener must not initiate periodic pings");

      byte[] ping = CotProtocol.controlEvent("peer&1", CotControlEvent.PING, Instant.now());
      fixture.protocol.processPacket(packet(Arrays.copyOfRange(ping, 0, 20)));
      fixture.protocol.processPacket(packet(Arrays.copyOfRange(ping, 20, ping.length)));
      fixture.selected(SelectionKey.OP_WRITE);
      String pong = wire.toString(StandardCharsets.UTF_8);
      assertTrue(pong.contains("type=\"t-x-c-t-r\""));
      assertTrue(pong.contains("uid=\"peer&amp;1-pong\""));
      verify(destination, never()).storeMessage(any(Message.class));

      byte[] application = event("contact", "t-x-c-t");
      fixture.protocol.processPacket(packet(application));
      ArgumentCaptor<Message> published = ArgumentCaptor.forClass(Message.class);
      verify(destination).storeMessage(published.capture());
      assertArrayEquals(application, published.getValue().getOpaqueData());
    }
  }

  @Test
  void disabled_ping_interval_does_not_send_periodic_pings() throws Exception {
    CotProtocolConfigDTO config = gatewayConfig();
    config.setPingIntervalMillis(0);
    try (Fixture fixture = new Fixture(config, true)) {
      ByteArrayOutputStream wire = new ByteArrayOutputStream();
      captureWrites(fixture, wire);
      fixture.selected(SelectionKey.OP_WRITE);
      wire.reset();
      assertEquals(0, fixture.protocol.getTimeOut());
      fixture.protocol.sendKeepAlive();
      fixture.selected(SelectionKey.OP_WRITE);
      assertEquals(0, wire.size());
    }
  }

  private static Packet packet(byte[] data) {
    Packet packet = new Packet(data.length, false);
    packet.put(data);
    packet.flip();
    return packet;
  }

  private static void captureWrites(Fixture fixture, ByteArrayOutputStream wire) throws Exception {
    when(fixture.endpoint.sendPacket(any())).thenAnswer(invocation -> {
      Packet packet = invocation.getArgument(0);
      byte[] written = new byte[packet.available()];
      packet.get(written);
      wire.writeBytes(written);
      return written.length;
    });
  }

  private static CotProtocolConfigDTO gatewayConfig() {
    CotGatewayIdentityDTO identity = new CotGatewayIdentityDTO();
    identity.setUid("MAPS-SYD-GATEWAY");
    identity.setCallsign("MAPS & SYD");
    identity.setDevice("Gateway");
    identity.setPlatform("MapsMessaging");
    identity.setOs("Java");
    identity.setVersion("4.6.0");
    CotProtocolConfigDTO config = new CotProtocolConfigDTO();
    config.setGatewayIdentity(identity);
    return config;
  }

  private static byte[] event(String uid, String text) {
    return ("<event version='2.0' uid='" + uid + "' type='a-f-G-U-C' how='m-g' "
        + "time='2026-10-29T00:00:00Z' start='2026-10-29T00:00:00Z' stale='2026-10-29T00:01:00Z'>"
        + "<point lat='1' lon='2' hae='3' ce='4' le='5'/><detail><remarks>" + text
        + "</remarks></detail></event>").getBytes(StandardCharsets.UTF_8);
  }

  private static final class Fixture implements AutoCloseable {
    private final boolean originalJmx = JMXManager.isEnableJMX();
    private final EndPoint endpoint = mock(EndPoint.class);
    private final SessionManager manager = mock(SessionManager.class);
    private final Session session = mock(Session.class);
    private final MockedStatic<SessionManager> managerStatic;
    private final SimpleTaskScheduler scheduler = mock(SimpleTaskScheduler.class);
    private final ScheduledFuture<?> announcementFuture = mock(ScheduledFuture.class);
    private final MockedStatic<SimpleTaskScheduler> schedulerStatic;
    private final CotProtocol protocol;
    private final Selectable selector;

    private Fixture() throws Exception {
      this(new CotProtocolConfigDTO(), false);
    }

    private Fixture(CotProtocolConfigDTO protocolConfig, boolean outbound) throws Exception {
      JMXManager.setEnableJMX(false);
      EndPointServerConfigDTO config = mock(EndPointServerConfigDTO.class);
      EndPointConfigDTO buffers = new EndPointConfigDTO("tcp");
      buffers.setServerWriteBufferSize(128);
      when(endpoint.getConfig()).thenReturn(config);
      when(config.getEndPointConfig()).thenReturn(buffers);
      when(config.getUrl()).thenReturn("tcp://localhost:8087");
      when(endpoint.getJMXTypePath()).thenReturn(List.of());
      when(endpoint.getEndPointStatus()).thenReturn(mock(EndPointStatus.class));
      when(manager.create(any(), any())).thenReturn(session);
      managerStatic = mockStatic(SessionManager.class);
      managerStatic.when(SessionManager::getInstance).thenReturn(manager);
      schedulerStatic = mockStatic(SimpleTaskScheduler.class);
      schedulerStatic.when(SimpleTaskScheduler::getInstance).thenReturn(scheduler);
      doReturn(announcementFuture).when(scheduler).scheduleAtFixedRate(any(Runnable.class), anyLong(), anyLong(), eq(TimeUnit.MILLISECONDS));
      protocol = new CotProtocol(endpoint, new Packet(0, false), protocolConfig, outbound);
      ArgumentCaptor<Selectable> callback = ArgumentCaptor.forClass(Selectable.class);
      verify(endpoint).register(eq(SelectionKey.OP_READ), callback.capture());
      selector = callback.getValue();
    }

    private MessageEvent delivery(byte[] xml, Runnable completion) {
      SubscribedEventManager subscription = mock(SubscribedEventManager.class);
      when(subscription.getContext()).thenReturn(new SubscriptionContext("/cot/out"));
      return new MessageEvent("/cot/out", subscription, new MessageBuilder().setOpaqueData(xml).build(), completion);
    }

    private void selected(int selection) {
      selector.selected(selector, null, selection);
    }

    @Override
    public void close() throws Exception {
      try {
        protocol.close();
      } finally {
        schedulerStatic.close();
        managerStatic.close();
        JMXManager.setEnableJMX(originalJmx);
      }
    }
  }
}
