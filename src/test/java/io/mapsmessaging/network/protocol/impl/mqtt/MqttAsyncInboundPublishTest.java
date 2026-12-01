/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.network.protocol.impl.mqtt;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.Session;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.config.protocol.impl.MqttConfig;
import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.EndPointStatus;
import io.mapsmessaging.network.io.ServerPacket;
import io.mapsmessaging.network.io.impl.SelectorTask;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.listeners.PublishListener;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubAck;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubRec;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.Publish;
import io.mapsmessaging.network.protocol.impl.mqtt5.MQTT5Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt5.listeners.PublishListener5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.Disconnect5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.PubAck5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.PubRec5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.Publish5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.StatusCode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MqttAsyncInboundPublishTest {

  private static final AtomicInteger IDS = new AtomicInteger();

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qos0ReturnsBeforeStorageAndDoesNotAcknowledge(boolean mqtt5) throws Exception {
    Fixture fixture = new Fixture(mqtt5);
    assertNull(fixture.publish(QualityOfService.AT_MOST_ONCE, 0));
    assertEquals(1, fixture.outstanding());
    verify(fixture.destination).storeMessageAsync(any());
    verify(fixture.session, never()).startTransaction(anyString());
    assertTrue(fixture.frames.isEmpty());

    fixture.completion.complete(2);
    fixture.drain();
    assertEquals(0, fixture.outstanding());
    assertTrue(fixture.frames.isEmpty());
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qos1AcknowledgesOnlyAfterSuccessfulStorage(boolean mqtt5) throws Exception {
    Fixture fixture = new Fixture(mqtt5);
    assertNull(fixture.publish(QualityOfService.AT_LEAST_ONCE, 7));
    assertEquals(1, fixture.outstanding());
    assertTrue(fixture.frames.isEmpty());
    verify(fixture.session, never()).startTransaction(anyString());
    verify(fixture.destination, never()).storeMessage(any());

    fixture.completion.complete(0);
    assertTrue(fixture.frames.isEmpty());
    fixture.drain();

    assertEquals(0, fixture.outstanding());
    assertEquals(1, fixture.frames.size());
    if (mqtt5) {
      PubAck5 ack = assertInstanceOf(PubAck5.class, fixture.frames.getFirst());
      assertEquals(StatusCode.NO_MATCHING_SUBSCRIBERS, ack.getStatusCode());
      assertEquals(1, ((MQTT5Protocol) fixture.protocol).getPendingInboundQos1());
      ack.complete();
      assertEquals(0, ((MQTT5Protocol) fixture.protocol).getPendingInboundQos1());
    } else {
      assertInstanceOf(PubAck.class, fixture.frames.getFirst()).complete();
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qos1StorageFailureClosesWithoutAcknowledgement(boolean mqtt5) throws Exception {
    Fixture fixture = new Fixture(mqtt5);
    fixture.publish(QualityOfService.AT_LEAST_ONCE, 8);
    fixture.completion.completeExceptionally(new IOException("storage failed"));
    fixture.drain();

    assertEquals(0, fixture.outstanding());
    assertTrue(fixture.frames.isEmpty());
    verify(fixture.endpoint).close();
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qos2AcknowledgesOnlyAfterPreparation(boolean mqtt5) throws Exception {
    Fixture fixture = new Fixture(mqtt5);
    CompletableFuture<io.mapsmessaging.engine.session.PreparedMessageHandle> prepared = new CompletableFuture<>();
    when(fixture.session.ownsInboundTransactions()).thenReturn(true);
    doReturn(prepared).when(fixture.session).prepareInboundTransaction(eq(9), eq(fixture.destination), any());

    assertNull(fixture.publish(QualityOfService.EXACTLY_ONCE, 9));
    verify(fixture.session).prepareInboundTransaction(eq(9), eq(fixture.destination), any());
    verify(fixture.session, never()).startTransaction(anyString());
    verify(fixture.destination, never()).storeMessageAsync(any());
    assertTrue(fixture.frames.isEmpty());

    prepared.complete(new io.mapsmessaging.engine.session.PreparedMessageHandle(fixture.destination, 1L << 40));
    fixture.drain();
    assertEquals(1, fixture.frames.size());
    if (mqtt5) {
      assertInstanceOf(PubRec5.class, fixture.frames.getFirst());
    } else {
      assertInstanceOf(PubRec.class, fixture.frames.getFirst());
    }
  }

  @ParameterizedTest
  @ValueSource(booleans = {false, true})
  void qos2PreparationFailureDoesNotAcknowledge(boolean mqtt5) throws Exception {
    Fixture fixture = new Fixture(mqtt5);
    CompletableFuture<io.mapsmessaging.engine.session.PreparedMessageHandle> prepared = new CompletableFuture<>();
    when(fixture.session.ownsInboundTransactions()).thenReturn(true);
    doReturn(prepared).when(fixture.session).prepareInboundTransaction(eq(9), eq(fixture.destination), any());

    assertNull(fixture.publish(QualityOfService.EXACTLY_ONCE, 9));
    prepared.completeExceptionally(new IOException("prepare failed"));
    fixture.drain();

    assertTrue(fixture.frames.isEmpty());
    verify(fixture.endpoint).close();
  }

  @Test
  void mqtt5ReceiveMaximumIncludesUnwrittenQos1Acknowledgements() throws Exception {
    Fixture fixture = new Fixture(true);
    for (int packetId = 1; packetId <= 10; packetId++) {
      assertNull(fixture.publish(QualityOfService.AT_LEAST_ONCE, packetId));
    }
    fixture.completion.complete(1);
    fixture.drain();
    assertEquals(10, ((MQTT5Protocol) fixture.protocol).getPendingInboundQos1());
    Disconnect5 disconnect = assertInstanceOf(Disconnect5.class, fixture.publish(QualityOfService.AT_LEAST_ONCE, 11));
    assertEquals(StatusCode.RECEIVE_MAXIMUM_EXCEEDED, disconnect.getDisconnectReason());
  }

  @Test
  void mqtt5ReceiveMaximumIncludesSessionOwnedQos2Transactions() throws Exception {
    Fixture fixture = new Fixture(true);
    when(fixture.session.getPendingInboundTransactions()).thenReturn(10);

    Disconnect5 disconnect = assertInstanceOf(Disconnect5.class,
        fixture.publish(QualityOfService.EXACTLY_ONCE, 11));
    assertEquals(StatusCode.RECEIVE_MAXIMUM_EXCEEDED, disconnect.getDisconnectReason());
    verify(fixture.session, never()).prepareInboundTransaction(anyInt(), any(), any());
  }

  @Test
  void mqtt5DuplicateQos2AtReceiveMaximumDoesNotReserveAnotherSlot() throws Exception {
    Fixture fixture = new Fixture(true);
    CompletableFuture<io.mapsmessaging.engine.session.PreparedMessageHandle> prepared =
        new CompletableFuture<>();
    when(fixture.session.getPendingInboundTransactions()).thenReturn(10);
    when(fixture.session.hasInboundTransaction(9)).thenReturn(true);
    when(fixture.session.ownsInboundTransactions()).thenReturn(true);
    doReturn(prepared).when(fixture.session).getInboundPreparation(9);

    assertNull(fixture.publish(QualityOfService.EXACTLY_ONCE, 9));
    assertTrue(fixture.frames.isEmpty());
    prepared.complete(new io.mapsmessaging.engine.session.PreparedMessageHandle(fixture.destination, 1L << 40));
    fixture.drain();
    assertInstanceOf(PubRec5.class, fixture.frames.getFirst());
    verify(fixture.session, never()).prepareInboundTransaction(anyInt(), any(), any());
  }

  private static final class Fixture {
    private final EndPoint endpoint = mock(EndPoint.class);
    private final Session session = mock(Session.class);
    private final Destination destination = mock(Destination.class);
    private final SelectorTask selectorTask = mock(SelectorTask.class);
    private final ConcurrentLinkedQueue<Runnable> selector = new ConcurrentLinkedQueue<>();
    private final List<ServerPacket> frames = new ArrayList<>();
    private final CompletableFuture<Integer> completion = new CompletableFuture<>();
    private final Protocol protocol;

    private Fixture(boolean mqtt5) throws Exception {
      MqttConfig config = new MqttConfig();
      config.setMaxServerKeepAlive(60);
      config.setMaximumBufferSize(8192);
      config.setServerReceiveMaximum(10);
      EndPointServerConfigDTO serverConfig = new EndPointServerConfigDTO();
      serverConfig.setName("async-publish");
      serverConfig.setEndPointConfig(new EndPointConfigDTO("tcp"));
      serverConfig.setProtocolConfigs(List.of(config));
      int id = IDS.incrementAndGet();
      when(endpoint.getConfig()).thenReturn(serverConfig);
      when(endpoint.getName()).thenReturn("async-publish-" + id);
      when(endpoint.getJMXTypePath()).thenReturn(List.of("AsyncPublish=" + id));
      when(endpoint.getEndPointStatus()).thenReturn(mock(EndPointStatus.class));
      doAnswer(invocation -> {
        selector.offer(invocation.getArgument(0));
        return null;
      }).when(endpoint).executeOnSelector(any(Runnable.class));
      when(session.getName()).thenReturn("client");
      when(session.getInboundPreparation(anyInt())).thenReturn(null);
      when(session.findDestination(anyString(), eq(DestinationType.TOPIC)))
          .thenReturn(CompletableFuture.completedFuture(destination));
      when(destination.storeMessageAsync(any())).thenReturn(completion);

      protocol = mqtt5 ? new MQTT5Protocol(endpoint) : new MQTTProtocol(endpoint);
      setField(protocol.getClass(), protocol, "session", session);
      setField(Protocol.class, protocol, "selectorTask", selectorTask);
      doAnswer(invocation -> {
        frames.add(invocation.getArgument(0));
        return null;
      }).when(selectorTask).push(any(ServerPacket.class));
    }

    private ServerPacket publish(QualityOfService qos, int id) throws Exception {
      if (protocol instanceof MQTT5Protocol) {
        return new PublishListener5().handlePacket(new Publish5(new byte[]{1}, qos, id, "topic", false), session, endpoint, protocol);
      }
      return new PublishListener().handlePacket(new Publish(false, new byte[]{1}, qos, id, "topic"), session, endpoint, protocol);
    }

    private int outstanding() {
      return protocol instanceof MQTT5Protocol mqtt5 ? mqtt5.getOutstandingPublishes() : ((MQTTProtocol) protocol).getOutstandingPublishes();
    }

    private void drain() {
      Runnable callback;
      while ((callback = selector.poll()) != null) {
        callback.run();
      }
    }

    private static void setField(Class<?> type, Object target, String name, Object value) throws Exception {
      Field field = type.getDeclaredField(name);
      field.setAccessible(true);
      field.set(target, value);
    }
  }
}
