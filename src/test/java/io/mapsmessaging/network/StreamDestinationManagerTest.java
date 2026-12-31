/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause.
 */
package io.mapsmessaging.network;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.message.Message;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StreamDestinationManagerTest {

  private static final String TOPIC = "/aviation/adsb/123456";
  private final AtomicLong clock = new AtomicLong();
  private final List<Destination> deletions = new ArrayList<>();

  @Test
  void overlappingFeedsExtendOneConcreteTopicDeadlineAcrossPolls() throws Exception {
    StreamDestinationManager manager = manager();
    Destination first = mock(Destination.class);
    Destination second = mock(Destination.class);
    publish(manager, TOPIC, 100, first);
    advance(50);
    // The next poll may have a different API wrapper for the same destination.
    publish(manager, TOPIC, 100, second);
    advance(99);
    manager.scan();
    assertTrue(deletions.isEmpty());
    advance(1);
    manager.scan();
    assertEquals(List.of(second), deletions);
    manager.scan();
    assertEquals(1, deletions.size());
  }

  @Test
  void unmanagedFixedAndPotentiallySharedTemplatesAreNeverRetired() throws Exception {
    StreamDestinationManager manager = manager();
    Destination target = mock(Destination.class);
    manager.protectTemplate("/aviation//adsb/{hex}");
    publish(manager, TOPIC, 100, target);
    publish(manager, "/marine/ais/123", 0, target);
    manager.protectTemplate("/fixed/topic");
    publish(manager, "/fixed/topic", 100, target);
    advance(1000);
    manager.scan();
    assertTrue(deletions.isEmpty());
  }

  @Test
  void retainedAndOutstandingMessagesPreventIdleDeletion() throws Exception {
    StreamDestinationManager manager = manager();
    Destination target = mock(Destination.class);
    when(target.getRetained()).thenReturn(mock(Message.class));
    publish(manager, TOPIC, 10, target);
    advance(10);
    manager.scan();
    assertTrue(deletions.isEmpty());
    when(target.getRetained()).thenReturn(null);
    when(target.getStoredMessages()).thenReturn(1L);
    advance(30_000);
    manager.scan();
    assertTrue(deletions.isEmpty());
    when(target.getStoredMessages()).thenReturn(0L);
    advance(30_000);
    manager.scan();
    assertEquals(List.of(target), deletions);
  }

  @Test
  void allocatedButFailedPublicationIsStillRetired() throws Exception {
    StreamDestinationManager manager = manager();
    Destination target = mock(Destination.class);
    assertThrows(IOException.class, () -> manager.publish(TOPIC, 100, () -> CompletableFuture.completedFuture(target), destination -> {
      throw new IOException("publish failed");
    }));
    advance(100);
    manager.scan();
    assertEquals(List.of(target), deletions);
  }

  @Test
  void failureRetainsDestinationAndRetriesWithoutTightLoop() throws Exception {
    Destination target = mock(Destination.class);
    AtomicInteger attempts = new AtomicInteger();
    StreamDestinationManager manager = new StreamDestinationManager(destination -> {
      deletions.add(destination);
      return attempts.incrementAndGet() == 1 ? CompletableFuture.failedFuture(new IOException("deletion failed")) : CompletableFuture.completedFuture(null);
    }, clock::get);
    publish(manager, TOPIC, 100, target);
    advance(100);
    manager.scan();
    manager.scan();
    assertEquals(1, attempts.get());
    advance(30_000);
    manager.scan();
    assertEquals(List.of(target, target), deletions);
  }

  @Test
  void publicationReservationAndDeletionBarrierProtectReplacement() throws Exception {
    Destination original = mock(Destination.class);
    Destination replacement = mock(Destination.class);
    CompletableFuture<Void> deletion = new CompletableFuture<>();
    StreamDestinationManager manager = new StreamDestinationManager(destination -> {
      deletions.add(destination);
      return deletion;
    }, clock::get);
    CountDownLatch publishing = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    AtomicInteger newLookups = new AtomicInteger();
    try (ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor()) {
      Future<?> first = workers.submit(() -> {
        manager.publish(TOPIC, 100, () -> CompletableFuture.completedFuture(original), destination -> {
          publishing.countDown();
          try {
            if (!release.await(5, TimeUnit.SECONDS)) {
              throw new IOException("publication did not resume");
            }
          } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new IOException(failure);
          }
        });
        return null;
      });
      try {
        assertTrue(publishing.await(5, TimeUnit.SECONDS));
        advance(100);
        manager.scan();
        assertTrue(deletions.isEmpty());
      } finally {
        release.countDown();
      }
      first.get(5, TimeUnit.SECONDS);
      advance(100);
      manager.scan();
      assertEquals(List.of(original), deletions);
      CountDownLatch attempting = new CountDownLatch(1);
      Future<?> next = workers.submit(() -> {
        attempting.countDown();
        manager.publish(TOPIC, 100, () -> {
          newLookups.incrementAndGet();
          return CompletableFuture.completedFuture(replacement);
        }, destination -> assertSame(replacement, destination));
        return null;
      });
      try {
        assertTrue(attempting.await(5, TimeUnit.SECONDS));
        assertThrows(TimeoutException.class, () -> next.get(100, TimeUnit.MILLISECONDS));
        manager.scan();
        assertEquals(0, newLookups.get());
      } finally {
        deletion.complete(null);
      }
      next.get(5, TimeUnit.SECONDS);
      assertEquals(1, newLookups.get());
      assertEquals(List.of(original), deletions);
    }
  }

  private StreamDestinationManager manager() {
    return new StreamDestinationManager(destination -> {
      deletions.add(destination);
      return CompletableFuture.completedFuture(null);
    }, clock::get);
  }

  private static void publish(StreamDestinationManager manager, String topic, long timeout, Destination target) throws IOException {
    manager.publish(topic, timeout, () -> CompletableFuture.completedFuture(target), destination -> assertSame(target, destination));
  }

  private void advance(long millis) {
    clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(millis));
  }
}
