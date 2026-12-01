/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.engine.session;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.message.Message;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class InboundTransactionStateTest {

  private static final long MESSAGE_ID = 1L << 40;
  private static final int PACKET_ID = 65535;

  @Test
  void duplicatePublishAndPubRelShareOutstandingCompletions() throws Exception {
    InboundTransactionState state = new InboundTransactionState();
    SessionImpl session = mock(SessionImpl.class);
    Destination destination = mock(Destination.class);
    Message message = mock(Message.class);
    CompletableFuture<Long> storage = new CompletableFuture<>();
    CompletableFuture<Void> publication = new CompletableFuture<>();
    when(destination.prepareTransactionalMessage(message)).thenReturn(storage);
    when(destination.commitTransactionalMessage(MESSAGE_ID)).thenReturn(publication);
    state.attach(session);

    CompletableFuture<PreparedMessageHandle> first = state.prepare(session, PACKET_ID, destination, message);
    assertSame(first, state.prepare(session, PACKET_ID, destination, message));
    assertEquals(1, state.size());
    assertFalse(first.isDone());
    verify(destination).prepareTransactionalMessage(message);

    CompletableFuture<Void> commit = state.commit(session, PACKET_ID);
    assertSame(commit, state.commit(session, PACKET_ID));
    verify(destination, never()).commitTransactionalMessage(anyLong());

    storage.complete(MESSAGE_ID);
    assertEquals(MESSAGE_ID, first.join().messageId());
    verify(destination).commitTransactionalMessage(MESSAGE_ID);
    assertFalse(state.acknowledge(session, PACKET_ID, commit));
    publication.complete(null);
    assertTrue(commit.isDone());
    assertTrue(state.contains(session, PACKET_ID));
    assertTrue(state.acknowledge(session, PACKET_ID, commit));
    assertFalse(state.contains(session, PACKET_ID));
    assertNull(state.commit(session, PACKET_ID));
    verify(destination).commitTransactionalMessage(MESSAGE_ID);
  }

  @Test
  void reconnectPreservesPendingMessageAndRejectsStaleConnection() throws Exception {
    InboundTransactionState state = new InboundTransactionState();
    SessionImpl original = mock(SessionImpl.class);
    SessionImpl replacement = mock(SessionImpl.class);
    Destination destination = mock(Destination.class);
    Message message = mock(Message.class);
    when(destination.prepareTransactionalMessage(message)).thenReturn(CompletableFuture.completedFuture(MESSAGE_ID));
    when(destination.commitTransactionalMessage(MESSAGE_ID)).thenReturn(CompletableFuture.completedFuture(null));
    state.attach(original);
    CompletableFuture<PreparedMessageHandle> prepared = state.prepare(original, PACKET_ID, destination, message);

    state.detach(original);
    state.attach(replacement);
    state.detach(original);
    assertTrue(state.isOwner(replacement));
    assertSame(prepared, state.get(replacement, PACKET_ID));
    assertTrue(state.commit(original, PACKET_ID).isCompletedExceptionally());
    verify(destination, never()).abortTransactionalMessage(anyLong());

    CompletableFuture<Void> commit = state.commit(replacement, PACKET_ID);
    commit.join();
    assertFalse(state.acknowledge(original, PACKET_ID, commit));
    assertTrue(state.acknowledge(replacement, PACKET_ID, commit));
  }

  @Test
  void permanentCloseWaitsForPreparationAndAbort() throws Exception {
    InboundTransactionState state = new InboundTransactionState();
    SessionImpl session = mock(SessionImpl.class);
    Destination destination = mock(Destination.class);
    Message message = mock(Message.class);
    CompletableFuture<Long> storage = new CompletableFuture<>();
    CompletableFuture<Void> abort = new CompletableFuture<>();
    when(destination.prepareTransactionalMessage(message)).thenReturn(storage);
    when(destination.abortTransactionalMessage(MESSAGE_ID)).thenReturn(abort);
    state.attach(session);
    state.prepare(session, PACKET_ID, destination, message);

    CompletableFuture<Void> close = state.closeAsync();
    assertSame(close, state.closeAsync());
    assertFalse(close.isDone());
    assertFalse(state.isOwner(session));
    verify(destination, never()).abortTransactionalMessage(anyLong());

    storage.complete(MESSAGE_ID);
    verify(destination).abortTransactionalMessage(MESSAGE_ID);
    assertFalse(close.isDone());
    abort.complete(null);
    close.join();
    assertEquals(0, state.size());
    verify(destination, never()).commitTransactionalMessage(anyLong());
  }

  @Test
  void preparationFailureReleasesPacketIdentifierForReuse() throws Exception {
    InboundTransactionState state = new InboundTransactionState();
    SessionImpl session = mock(SessionImpl.class);
    Destination destination = mock(Destination.class);
    Message message = mock(Message.class);
    CompletableFuture<Long> failed = new CompletableFuture<>();
    when(destination.prepareTransactionalMessage(message)).thenReturn(failed, CompletableFuture.completedFuture(MESSAGE_ID));
    state.attach(session);

    CompletableFuture<PreparedMessageHandle> first = state.prepare(session, PACKET_ID, destination, message);
    failed.completeExceptionally(new IOException("storage failed"));
    assertTrue(first.isCompletedExceptionally());
    assertFalse(state.contains(session, PACKET_ID));

    CompletableFuture<PreparedMessageHandle> second = state.prepare(session, PACKET_ID, destination, message);
    assertEquals(MESSAGE_ID, second.join().messageId());
    assertNotSame(first, second);
    verify(destination, times(2)).prepareTransactionalMessage(message);
  }
}
