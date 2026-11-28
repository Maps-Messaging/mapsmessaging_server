/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.network.protocol.impl.mqtt;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

class InboundPublishFlowTest {

  @Test
  void creditsAreBoundedAndConcurrentCompletionsResumeOnce() throws Exception {
    Fixture fixture = new Fixture();
    List<CompletableFuture<Integer>> pending = new ArrayList<>();
    for (int index = 0; index < InboundPublishFlow.MAX_OUTSTANDING; index++) {
      CompletableFuture<Integer> completion = new CompletableFuture<>();
      pending.add(completion);
      fixture.flow.submit(() -> completion, null);
    }
    assertEquals(1000, fixture.flow.getOutstanding());
    assertTrue(fixture.flow.isReadPaused());
    assertEquals(1, fixture.suspends.get());
    assertThrows(IOException.class, () -> fixture.flow.submit(() -> CompletableFuture.completedFuture(1), null));

    try (ExecutorService workers = Executors.newFixedThreadPool(8)) {
      for (CompletableFuture<Integer> completion : pending) {
        workers.submit(() -> completion.complete(1));
      }
    }

    assertEquals(0, fixture.flow.getOutstanding());
    assertEquals(1, fixture.selector.size());
    fixture.drain();
    assertFalse(fixture.flow.isReadPaused());
    assertEquals(1, fixture.resumes.get());
  }

  @Test
  void completionDuringSuspensionCannotLoseResume() throws Exception {
    Fixture fixture = new Fixture();
    CompletableFuture<Integer> first = new CompletableFuture<>();
    InboundPublishFlow flow = new InboundPublishFlow(fixture.selector::offer,
        () -> {
          fixture.suspends.incrementAndGet();
          first.complete(0);
        },
        fixture::resume, fixture.failure::set);

    flow.submit(() -> first, null);
    for (int index = 1; index < InboundPublishFlow.MAX_OUTSTANDING; index++) {
      flow.submit(CompletableFuture::new, null);
    }

    assertEquals(999, flow.getOutstanding());
    assertTrue(flow.isReadPaused());
    fixture.drain();
    assertFalse(flow.isReadPaused());
    assertEquals(1, fixture.resumes.get());
    flow.close();
  }

  @Test
  void qos1AcknowledgementsWaitForSuccessfulCompletionAndPreserveOrder() throws Exception {
    Fixture fixture = new Fixture();
    List<Integer> acknowledgements = new ArrayList<>();
    List<Runnable> sent = new ArrayList<>();
    CompletableFuture<Integer> first = new CompletableFuture<>();
    CompletableFuture<Integer> second = new CompletableFuture<>();
    fixture.flow.submit(() -> first, (count, callback) -> {
      acknowledgements.add(count);
      sent.add(callback);
    });
    fixture.flow.submit(() -> second, (count, callback) -> {
      acknowledgements.add(count);
      sent.add(callback);
    });

    second.complete(2);
    fixture.drain();
    assertTrue(acknowledgements.isEmpty());
    assertEquals(2, fixture.flow.getOutstanding());

    first.complete(1);
    fixture.drain();
    assertEquals(List.of(1, 2), acknowledgements);
    assertEquals(0, fixture.flow.getOutstanding());
    assertEquals(2, fixture.flow.getPendingQos1());
    sent.forEach(Runnable::run);
    sent.forEach(Runnable::run);
    assertEquals(0, fixture.flow.getPendingQos1());
  }

  @Test
  void qos0ReleasesCreditIndependentlyOfAnEarlierQos1() throws Exception {
    Fixture fixture = new Fixture();
    CompletableFuture<Integer> first = new CompletableFuture<>();
    CompletableFuture<Integer> second = new CompletableFuture<>();
    fixture.flow.submit(() -> first, (count, callback) -> callback.run());
    fixture.flow.submit(() -> second, null);

    second.complete(1);
    assertEquals(1, fixture.flow.getOutstanding());
    first.complete(1);
    fixture.drain();
    assertEquals(0, fixture.flow.getOutstanding());
  }

  @Test
  void storageFailureClosesFlowWithoutAcknowledging() throws Exception {
    Fixture fixture = new Fixture();
    CompletableFuture<Integer> first = new CompletableFuture<>();
    CompletableFuture<Integer> second = new CompletableFuture<>();
    fixture.flow.submit(() -> first, (count, callback) -> fail("Unexpected PUBACK"));
    fixture.flow.submit(() -> second, null);

    IOException failure = new IOException("storage failed");
    first.completeExceptionally(failure);
    second.complete(0);
    fixture.drain();

    assertSame(failure, fixture.failure.get());
    assertEquals(0, fixture.flow.getOutstanding());
    assertEquals(0, fixture.flow.getPendingQos1());
    assertTrue(fixture.flow.isReadPaused());
  }

  @Test
  void cancellationAndSubmissionFailureReleaseCredits() throws Exception {
    Fixture cancelled = new Fixture();
    CompletableFuture<Integer> future = new CompletableFuture<>();
    cancelled.flow.submit(() -> future, (count, callback) -> fail("Unexpected PUBACK"));
    future.cancel(false);
    cancelled.drain();
    assertEquals(0, cancelled.flow.getOutstanding());
    assertEquals(0, cancelled.flow.getPendingQos1());
    assertNotNull(cancelled.failure.get());

    Fixture rejected = new Fixture();
    rejected.flow.submit(() -> { throw new IOException("rejected"); }, null);
    rejected.drain();
    assertEquals(0, rejected.flow.getOutstanding());
    assertNotNull(rejected.failure.get());
  }

  @Test
  void closedConnectionCannotSendStaleAcknowledgement() throws Exception {
    Fixture fixture = new Fixture();
    CompletableFuture<Integer> pending = new CompletableFuture<>();
    fixture.flow.submit(() -> pending, (count, callback) -> fail("Unexpected PUBACK"));
    fixture.flow.close();
    pending.complete(1);
    fixture.drain();
    assertEquals(0, fixture.flow.getOutstanding());
    assertEquals(0, fixture.flow.getPendingQos1());
    assertTrue(fixture.flow.isReadPaused());
  }

  private static final class Fixture {
    private final ConcurrentLinkedQueue<Runnable> selector = new ConcurrentLinkedQueue<>();
    private final AtomicInteger suspends = new AtomicInteger();
    private final AtomicInteger resumes = new AtomicInteger();
    private final AtomicReference<Throwable> failure = new AtomicReference<>();
    private final InboundPublishFlow flow = new InboundPublishFlow(selector::offer,
        suspends::incrementAndGet, this::resume, failure::set);

    private void resume(Runnable beforeReplay) {
      selector.offer(() -> {
        beforeReplay.run();
        resumes.incrementAndGet();
      });
    }

    private void drain() {
      Runnable callback;
      while ((callback = selector.poll()) != null) {
        callback.run();
      }
    }
  }
}
