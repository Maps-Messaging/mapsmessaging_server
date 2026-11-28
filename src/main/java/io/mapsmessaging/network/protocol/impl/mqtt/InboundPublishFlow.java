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

package io.mapsmessaging.network.protocol.impl.mqtt;

import java.io.IOException;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/** Per-connection publication credits. Submission and acknowledgement draining run on the selector. */
public final class InboundPublishFlow {

  public static final int MAX_OUTSTANDING = 1000;

  @FunctionalInterface
  public interface Storage {
    CompletableFuture<Integer> store() throws IOException;
  }

  @FunctionalInterface
  public interface ReadSuspension {
    void suspend() throws IOException;
  }

  @FunctionalInterface
  public interface Acknowledgement {
    void send(int matched, Runnable sent);
  }

  private static final class PendingAck {
    private final Acknowledgement acknowledgement;
    private final long submittedNanos = System.nanoTime();
    private final CompletableFuture<Integer> completion = new CompletableFuture<>();
    private final AtomicBoolean receiveCreditReleased = new AtomicBoolean();

    private PendingAck(Acknowledgement acknowledgement) {
      this.acknowledgement = acknowledgement;
    }
  }

  private final AtomicInteger outstanding = new AtomicInteger();
  private final AtomicInteger pendingQos1 = new AtomicInteger();
  private final AtomicBoolean paused = new AtomicBoolean();
  private final AtomicBoolean resumeQueued = new AtomicBoolean();
  private final AtomicBoolean drainQueued = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final ConcurrentLinkedQueue<PendingAck> acknowledgements = new ConcurrentLinkedQueue<>();
  private final Consumer<Runnable> executeOnSelector;
  private final ReadSuspension suspendReads;
  private final Consumer<Runnable> resumeReads;
  private final Consumer<Throwable> failureHandler;
  private volatile long lastResumeTime;
  private volatile String closeDiagnostics;

  public InboundPublishFlow(Consumer<Runnable> executeOnSelector, ReadSuspension suspendReads,
      Consumer<Runnable> resumeReads, Consumer<Throwable> failureHandler) {
    this.executeOnSelector = executeOnSelector;
    this.suspendReads = suspendReads;
    this.resumeReads = resumeReads;
    this.failureHandler = failureHandler;
  }

  public int getOutstanding() {
    return outstanding.get();
  }

  /** QoS 1 receive slots remain occupied until the PUBACK is written, not just queued. */
  public int getPendingQos1() {
    return pendingQos1.get();
  }

  /** Age of the oldest acknowledgement still awaiting dispatch, including engine processing. */
  public long getOldestPendingAckMillis() {
    PendingAck head = acknowledgements.peek();
    return head == null ? 0L : java.util.concurrent.TimeUnit.NANOSECONDS.toMillis(Math.max(0L, System.nanoTime() - head.submittedNanos));
  }

  public int getQueuedAcknowledgements() {
    return acknowledgements.size();
  }

  public boolean isReadPaused() {
    return paused.get() || closed.get();
  }

  public String publicationDiagnostics() {
    return "outstanding=" + getOutstanding() + ", pendingQos1=" + getPendingQos1()
        + ", queuedAcknowledgements=" + getQueuedAcknowledgements() + ", oldestPendingAckMillis=" + getOldestPendingAckMillis()
        + ", publishReadPaused=" + paused.get();
  }

  public String getCloseDiagnostics() {
    return closeDiagnostics;
  }

  public long getLastResumeTime() {
    return lastResumeTime;
  }

  public void submit(Storage storage, Acknowledgement acknowledgement) throws IOException {
    int count;
    do {
      count = outstanding.get();
      if (closed.get() || count >= MAX_OUTSTANDING) {
        throw new IOException("Inbound publication credits unavailable");
      }
    } while (!outstanding.compareAndSet(count, count + 1));

    PendingAck pending = acknowledgement == null ? null : new PendingAck(acknowledgement);
    if (pending != null) {
      pendingQos1.incrementAndGet();
      acknowledgements.offer(pending);
    }
    if (closed.get()) {
      if (pending == null) {
        releaseCredit();
      } else if (acknowledgements.remove(pending)) {
        releaseReceiveCredit(pending);
        releaseCredit();
      }
      throw new IOException("Inbound publication flow is closed");
    }

    try {
      if (count + 1 == MAX_OUTSTANDING && paused.compareAndSet(false, true)) {
        suspendReads.suspend();
        // A worker may have completed between the credit reservation and the suspension.
        requestResume();
      }
      Objects.requireNonNull(storage.store()).whenComplete((matched, failure) -> complete(pending, matched, failure));
    } catch (IOException | RuntimeException failure) {
      complete(pending, null, failure);
    } catch (Error failure) {
      complete(pending, null, failure);
      throw failure;
    }
  }

  private void complete(PendingAck pending, Integer matched, Throwable failure) {
    if (pending == null) {
      try {
        if (failure != null) fail(failure);
      } finally {
        releaseCredit();
      }
    } else if (failure != null) {
      pending.completion.completeExceptionally(failure);
      fail(failure);
    } else {
      pending.completion.complete(matched);
      requestAckDrain();
    }
  }

  private void requestAckDrain() {
    PendingAck head = acknowledgements.peek();
    if (!closed.get() && head != null && head.completion.isDone() && drainQueued.compareAndSet(false, true)) {
      try {
        executeOnSelector.accept(this::drainAcknowledgements);
      } catch (RuntimeException failure) {
        drainQueued.set(false);
        fail(failure);
      }
    }
  }

  private void drainAcknowledgements() {
    try {
      while (!closed.get()) {
        PendingAck head = acknowledgements.peek();
        if (head == null || !head.completion.isDone()) break;
        PendingAck pending = acknowledgements.poll();
        if (pending == null) break;
        try {
          if (closed.get()) {
            releaseReceiveCredit(pending);
          } else {
            pending.acknowledgement.send(pending.completion.join(), () -> releaseReceiveCredit(pending));
          }
        } catch (RuntimeException failure) {
          releaseReceiveCredit(pending);
          fail(failure);
        } finally {
          releaseCredit();
        }
      }
    } finally {
      drainQueued.set(false);
      requestAckDrain();
    }
  }

  private void releaseReceiveCredit(PendingAck pending) {
    if (pending.receiveCreditReleased.compareAndSet(false, true)) {
      pendingQos1.decrementAndGet();
    }
  }

  private void releaseCredit() {
    outstanding.decrementAndGet();
    requestResume();
  }

  private void requestResume() {
    if (!closed.get() && paused.get() && outstanding.get() < MAX_OUTSTANDING && resumeQueued.compareAndSet(false, true)) {
      try {
        resumeReads.accept(() -> {
          if (!closed.get() && paused.get() && outstanding.get() < MAX_OUTSTANDING) {
            lastResumeTime = System.currentTimeMillis();
            paused.set(false);
          }
          resumeQueued.set(false);
        });
      } catch (RuntimeException failure) {
        resumeQueued.set(false);
        fail(failure);
      }
    }
  }

  private void fail(Throwable failure) {
    if (closeFlow()) {
      try {
        executeOnSelector.accept(() -> failureHandler.accept(failure));
      } catch (RuntimeException dispatchFailure) {
        failure.addSuppressed(dispatchFailure);
        failureHandler.accept(failure);
      }
    }
  }

  public void close() {
    closeFlow();
  }

  private boolean closeFlow() {
    if (!closed.compareAndSet(false, true)) return false;
    if (getOutstanding() != 0 || getPendingQos1() != 0) {
      closeDiagnostics = publicationDiagnostics();
    }
    PendingAck pending;
    while ((pending = acknowledgements.poll()) != null) {
      releaseReceiveCredit(pending);
      releaseCredit();
    }
    return true;
  }
}
