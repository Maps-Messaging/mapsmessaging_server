/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.network.io.impl;

import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SelectorTaskPublishPauseTest {

  @Test
  void bufferedReplayCanSuspendAgainWithoutReregisteringRead() throws Exception {
    SelectorCallback callback = mock(SelectorCallback.class);
    EndPoint endpoint = mock(EndPoint.class);
    EndPointConfigDTO config = mock(EndPointConfigDTO.class);
    when(callback.getEndPoint()).thenReturn(endpoint);
    when(config.getServerReadBufferSize()).thenReturn(1024L);
    when(config.getServerWriteBufferSize()).thenReturn(1024L);
    AtomicBoolean paused = new AtomicBoolean(true);
    when(callback.isReadPaused()).thenAnswer(invocation -> paused.get());
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(endpoint).executeOnSelector(any(Runnable.class));

    SelectorTask task = new SelectorTask(callback, config);
    Packet data = new Packet(8, false);
    data.put((byte) 1);
    data.put((byte) 2);
    data.flip();
    task.getReadTask().pushOutstandingData(data);
    task.suspendReads();
    when(callback.processPacket(any(Packet.class))).thenAnswer(invocation -> {
      Packet packet = invocation.getArgument(0);
      packet.get();
      paused.set(true);
      task.suspendReads();
      return true;
    });

    task.resumeReadsOnSelector(() -> paused.set(false));
    assertTrue(paused.get());
    verify(callback).processPacket(any(Packet.class));
    verify(endpoint, never()).register(anyInt(), any());

    when(callback.processPacket(any(Packet.class))).thenAnswer(invocation -> {
      Packet packet = invocation.getArgument(0);
      assertEquals(2, packet.get());
      return true;
    });
    task.resumeReadsOnSelector(() -> paused.set(false));
    assertFalse(paused.get());
    verify(endpoint).register(eq(java.nio.channels.SelectionKey.OP_READ), same(task));
  }
}
