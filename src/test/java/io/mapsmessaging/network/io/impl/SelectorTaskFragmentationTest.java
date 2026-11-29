/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.network.io.impl;

import io.mapsmessaging.dto.rest.config.network.EndPointConfigDTO;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.Packet;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.nio.channels.SelectionKey;
import java.util.concurrent.FutureTask;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.nio.channels.SelectionKey.OP_READ;
import static java.nio.channels.SelectionKey.OP_WRITE;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SelectorTaskFragmentationTest {
  private final SelectorCallback callback = mock(SelectorCallback.class);
  private final EndPoint endpoint = mock(EndPoint.class);
  private final SelectionKey key = mock(SelectionKey.class);
  private final AtomicInteger interests = new AtomicInteger();
  private final AtomicBoolean paused = new AtomicBoolean();
  private SelectorTask task;

  @BeforeEach
  void setUp() throws Exception {
    EndPointConfigDTO config = mock(EndPointConfigDTO.class);
    when(config.getServerReadBufferSize()).thenReturn(1024L);
    when(config.getServerWriteBufferSize()).thenReturn(1024L);
    when(callback.getEndPoint()).thenReturn(endpoint);
    when(callback.isReadPaused()).thenAnswer(invocation -> paused.get());
    when(key.isValid()).thenReturn(true);
    when(key.interestOps()).thenAnswer(invocation -> interests.get());
    when(endpoint.register(anyInt(), any())).thenAnswer(invocation -> {
      interests.set(invocation.getArgument(0));
      FutureTask<SelectionKey> result = new FutureTask<>(() -> key);
      result.run();
      return result;
    });
    doAnswer(invocation -> {
      invocation.<Runnable>getArgument(0).run();
      return null;
    }).when(endpoint).executeOnSelector(any(Runnable.class));
    task = new SelectorTask(callback, config);
    task.register(OP_READ);
  }

  @Test
  void preservesWriteInterestAndRestoresRead() throws Exception {
    task.register(OP_WRITE);
    assertTrue(task.suspendFragmentedReads(10));
    assertEquals(OP_WRITE, interests.get());
    task.register(OP_READ);
    assertEquals(OP_WRITE, interests.get());
    task.resumeFragmentedReadsOnSelector();
    assertEquals(OP_READ | OP_WRITE, interests.get());
    verify(endpoint, never()).deregister(anyInt());
  }

  @Test
  void writesCanStartAndFinishDuringDelay() throws Exception {
    task.suspendFragmentedReads(10);
    assertEquals(0, interests.get());
    task.register(OP_WRITE);
    assertEquals(OP_WRITE, interests.get());
    task.cancel(OP_WRITE);
    assertEquals(0, interests.get());
    task.resumeFragmentedReadsOnSelector();
    assertEquals(OP_READ, interests.get());
  }

  @Test
  void repairsMissingWriteInterestAtFragmentationTransitions() throws Exception {
    task.register(OP_WRITE);
    interests.set(OP_READ);
    task.suspendFragmentedReads(10);
    assertEquals(OP_WRITE, interests.get());
    interests.set(0);
    task.resumeFragmentedReadsOnSelector();
    assertEquals(OP_READ | OP_WRITE, interests.get());
  }

  @Test
  void fragmentationExpiryDoesNotReleasePublicationPause() throws Exception {
    task.register(OP_WRITE);
    task.suspendFragmentedReads(10);
    paused.set(true);
    task.suspendReads();
    task.resumeFragmentedReadsOnSelector();
    assertEquals(OP_WRITE, interests.get());
    task.resumeReadsOnSelector(() -> paused.set(false));
    assertEquals(OP_READ | OP_WRITE, interests.get());
  }

  @Test
  void publicationResumeDefersBufferedReplayUntilFragmentationExpires() throws Exception {
    task.register(OP_WRITE);
    task.suspendFragmentedReads(10);
    paused.set(true);
    task.suspendReads();
    Packet bytes = new Packet(8, false);
    bytes.put((byte) 1);
    bytes.flip();
    task.getReadTask().pushOutstandingData(bytes);
    when(callback.processPacket(any(Packet.class))).thenAnswer(invocation -> {
      Packet packet = invocation.getArgument(0);
      assertEquals(1, packet.get());
      return true;
    });
    task.resumeReadsOnSelector(() -> paused.set(false));
    verify(callback, never()).processPacket(any(Packet.class));
    assertEquals(OP_WRITE, interests.get());
    task.resumeFragmentedReadsOnSelector();
    verify(callback).processPacket(any(Packet.class));
    assertEquals(OP_READ | OP_WRITE, interests.get());
  }

  @Test
  void explicitReadCancellationAndCloseAreNotUndoneByTimer() throws Exception {
    task.register(OP_WRITE);
    task.suspendFragmentedReads(10);
    task.cancel(OP_READ);
    task.resumeFragmentedReadsOnSelector();
    assertEquals(OP_WRITE, interests.get());
    task.register(OP_READ);
    task.suspendFragmentedReads(10);
    task.close();
    clearInvocations(endpoint);
    task.resumeFragmentedReadsOnSelector();
    verify(endpoint, never()).register(anyInt(), any());
  }
}
