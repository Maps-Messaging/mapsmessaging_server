/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause.
 */
package io.mapsmessaging.network;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Function;
import java.util.function.LongSupplier;
import java.util.function.Predicate;

/** Tracks explicitly managed stream output topics across connection and HTTP poll lifetimes. */
public final class StreamDestinationManager {

  private static final long RETRY_NANOS = TimeUnit.SECONDS.toNanos(30);
  private final Logger logger = LoggerFactory.getLogger(StreamDestinationManager.class);
  private final Function<Destination, CompletableFuture<Void>> deleteDestination;
  private final LongSupplier nanoClock;
  private final Map<String, Entry> entries = new ConcurrentHashMap<>();
  private final List<Predicate<String>> protectedTopics = new CopyOnWriteArrayList<>();
  private ScheduledFuture<?> scanTask;

  StreamDestinationManager(Function<Destination, CompletableFuture<Void>> deleteDestination) {
    this(deleteDestination, System::nanoTime);
  }

  StreamDestinationManager(Function<Destination, CompletableFuture<Void>> deleteDestination, LongSupplier nanoClock) {
    this.deleteDestination = deleteDestination;
    this.nanoClock = nanoClock;
  }

  /** Preserve fixed topics and any possible overlap with unmanaged stream templates. */
  void protectTemplate(String template) {
    if (template == null || template.isBlank()) {
      return;
    }
    int token = template.indexOf('{');
    if (token < 0) {
      protectedTopics.add(template::equals);
    } else {
      // TopicNameCompiler collapses repeated slashes. Match the literal prefix conservatively.
      String prefix = template.substring(0, token).replaceAll("/+", "/");
      protectedTopics.add(namespace -> namespace.startsWith(prefix));
    }
  }

  synchronized void start() {
    if (scanTask == null || scanTask.isDone()) {
      scanTask = SimpleTaskScheduler.getInstance().scheduleAtFixedRate(this::scan, 1, 1, TimeUnit.SECONDS);
    }
  }

  synchronized void stop() {
    if (scanTask != null) {
      scanTask.cancel(false);
      scanTask = null;
    }
    // Shutdown is not a request to delete every active topic. Preserve activity across a manager restart.
  }

  @FunctionalInterface
  public interface DestinationLookup {
    CompletableFuture<Destination> resolve() throws IOException;
  }

  @FunctionalInterface
  public interface Publication {
    void publish(Destination destination) throws IOException;
  }

  /** Reserve the concrete topic before lookup so retirement cannot overtake publication. */
  public void publish(String namespace, long idleTimeoutMillis, DestinationLookup lookup, Publication publication) throws IOException {
    if (idleTimeoutMillis <= 0 || isProtected(namespace)) {
      publication.publish(await(lookup.resolve(), namespace));
      return;
    }
    long timeoutNanos = TimeUnit.MILLISECONDS.toNanos(idleTimeoutMillis);
    Entry entry = reserve(namespace);
    boolean deferred = false;
    try {
      CompletableFuture<Destination> lookupFuture = lookup.resolve();
      Destination target;
      try {
        target = lookupFuture.get(10, TimeUnit.SECONDS);
      } catch (InterruptedException | TimeoutException failure) {
        // The normal lookup may still allocate a destination after the caller times out.
        deferred = true;
        lookupFuture.whenComplete((resolved, error) -> {
          try {
            if (error == null) {
              remember(entry, resolved, timeoutNanos);
            }
          } finally {
            release(namespace, entry);
          }
        });
        if (failure instanceof InterruptedException) {
          Thread.currentThread().interrupt();
        }
        throw new IOException("Unable to resolve stream destination " + namespace, failure);
      } catch (ExecutionException failure) {
        throw new IOException("Unable to resolve stream destination " + namespace, failure);
      }
      remember(entry, target, timeoutNanos);
      publication.publish(target);
      synchronized (entry) {
        if (target != null && !target.isClosed()) {
          entry.destination = target;
          extendDeadline(entry, nanoClock.getAsLong(), timeoutNanos);
        }
      }
    } finally {
      if (!deferred) {
        release(namespace, entry);
      }
    }
  }

  private boolean isProtected(String namespace) {
    return protectedTopics.stream().anyMatch(predicate -> predicate.test(namespace));
  }

  private Entry reserve(String namespace) throws IOException {
    for (;;) {
      Entry entry = entries.computeIfAbsent(namespace, ignored -> new Entry());
      CompletableFuture<Void> deletion;
      synchronized (entry) {
        if (entries.get(namespace) != entry) {
          continue;
        }
        deletion = entry.deletion;
        if (deletion == null) {
          entry.inFlight++;
          return entry;
        }
      }
      // Wait only for this namespace's logical deletion, never for physical UUID cleanup.
      await(deletion, namespace);
    }
  }

  private static <T> T await(CompletableFuture<T> future, String namespace) throws IOException {
    try {
      return future.get(10, TimeUnit.SECONDS);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted resolving stream destination " + namespace, failure);
    } catch (ExecutionException | TimeoutException failure) {
      throw new IOException("Unable to resolve stream destination " + namespace, failure);
    }
  }

  private void remember(Entry entry, Destination target, long timeoutNanos) {
    if (target == null) {
      return;
    }
    synchronized (entry) {
      if (!target.isClosed()) {
        if (entry.destination == null || entry.destination.isClosed()) {
          entry.hasDeadline = false;
          entry.retry = false;
          // Even an allocated destination whose first publication fails must eventually be retired.
          extendDeadline(entry, nanoClock.getAsLong(), timeoutNanos);
        }
        entry.destination = target;
      }
    }
  }

  /** Keep the latest deadline contributed by any successfully publishing managed source. */
  private static void extendDeadline(Entry entry, long now, long timeoutNanos) {
    if (!entry.hasDeadline || entry.deadline - now < timeoutNanos) {
      entry.deadline = now + timeoutNanos;
      entry.hasDeadline = true;
    }
  }

  private void release(String namespace, Entry entry) {
    synchronized (entry) {
      entry.inFlight--;
      if (entry.inFlight == 0 && entry.destination == null && entry.deletion == null) {
        entries.remove(namespace, entry);
      }
    }
  }

  void scan() {
    entries.forEach(this::expire);
  }

  private void expire(String namespace, Entry entry) {
    Destination target;
    CompletableFuture<Void> pending;
    synchronized (entry) {
      long now = nanoClock.getAsLong();
      if (entries.get(namespace) != entry || entry.inFlight != 0 || entry.deletion != null || entry.destination == null
          || !entry.hasDeadline || now - entry.deadline < 0 || (entry.retry && now - entry.retryAfter < 0) || isProtected(namespace)) {
        return;
      }
      target = entry.destination;
      pending = new CompletableFuture<>();
      entry.deletion = pending;
    }
    try {
      // The timeout is an ownership assertion, not permission to discard retained or outstanding stored messages.
      if (!target.isClosed() && (target.getRetained() != null || target.getStoredMessages() != 0)) {
        finish(namespace, entry, pending, false, null);
        return;
      }
      deleteDestination.apply(target).whenComplete((ignored, failure) -> finish(namespace, entry, pending, failure == null, failure));
    } catch (IOException | RuntimeException failure) {
      finish(namespace, entry, pending, false, failure);
    }
  }

  private void finish(String namespace, Entry entry, CompletableFuture<Void> pending, boolean deleted, Throwable failure) {
    synchronized (entry) {
      if (entry.deletion == pending) {
        if (deleted) {
          entries.remove(namespace, entry);
        } else {
          // A failed deletion retains its instance for reporting and a bounded subsequent retry.
          entry.retry = true;
          entry.retryAfter = nanoClock.getAsLong() + RETRY_NANOS;
        }
        entry.deletion = null;
      }
    }
    if (failure == null) {
      pending.complete(null);
    } else {
      logger.log(ServerLogMessages.NETWORK_STREAM_DESTINATION_DELETE_FAILED, failure, namespace);
      pending.completeExceptionally(failure);
    }
  }

  private static final class Entry {
    private Destination destination;
    private int inFlight;
    private boolean hasDeadline;
    private long deadline;
    private boolean retry;
    private long retryAfter;
    private CompletableFuture<Void> deletion;
  }
}
