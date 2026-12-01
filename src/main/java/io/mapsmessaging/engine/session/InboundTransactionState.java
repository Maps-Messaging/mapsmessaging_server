package io.mapsmessaging.engine.session;

import io.mapsmessaging.api.Destination;
import io.mapsmessaging.api.message.Message;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * Maintains inbound single-message transactions for a logical session.
 *
 * The owning SubscriptionController retains this state across persistent
 * session disconnection and reconnection.
 *
 * State is deliberately not persisted across server restarts.
 *
 * All map and connection ownership changes are synchronized. Destination
 * operations execute asynchronously outside the state monitor.
 */
public final class InboundTransactionState {

  private final Map<Integer, CompletableFuture<PreparedMessageHandle>> pending =
      new HashMap<>();

  private final Map<Integer, CompletableFuture<Void>> committing =
      new HashMap<>();

  private SessionImpl owner;
  private boolean closed;
  private CompletableFuture<Void> closeCompletion;

  /**
   * Associates the transaction state with the active connection.
   *
   * @param session the active session
   */
  public synchronized void attach(SessionImpl session) {
    if (closed) {
      throw new IllegalStateException("Inbound transaction state is closed");
    }
    owner = session;
  }

  /**
   * Detaches the specified connection without aborting pending messages.
   *
   * A stale connection cannot detach a replacement connection.
   *
   * @param session the session being detached
   */
  public synchronized void detach(SessionImpl session) {
    if (owner == session) {
      owner = null;
    }
  }

  /**
   * Determines whether the supplied session currently owns this state.
   *
   * @param session the session to check
   * @return true if the session is the active owner
   */
  public synchronized boolean isOwner(SessionImpl session) {
    return !closed && owner == session;
  }

  /**
   * Checks whether a packet identifier is reserved by an inbound
   * transaction, including transactions still being prepared.
   *
   * @param session the active session
   * @param packetId the packet identifier
   * @return true if the packet identifier is reserved
   */
  public synchronized boolean contains(
      SessionImpl session, int packetId) {
    return isOwner(session) && pending.containsKey(packetId);
  }

  /**
   * Returns the existing preparation, if present, allowing duplicate
   * PUBLISH packets to reuse the original storage completion.
   *
   * @param session the active session
   * @param packetId the packet identifier
   * @return the existing preparation future, or null if not found
   */
  public synchronized CompletableFuture<PreparedMessageHandle> get(
      SessionImpl session, int packetId) {

    if (!isOwner(session)) {
      return null;
    }
    return pending.get(packetId);
  }

  /**
   * Reserves a packet identifier and prepares the message asynchronously.
   *
   * Duplicate preparation requests return the original preparation
   * future rather than storing another message.
   *
   * A failed preparation releases the reserved packet identifier.
   *
   * @param session the active session
   * @param packetId the packet identifier
   * @param destination the destination owning the message
   * @param message the message to prepare
   * @return a future containing the prepared message handle
   */
  public CompletableFuture<PreparedMessageHandle> prepare(
      SessionImpl session,
      int packetId,
      Destination destination,
      Message message) {

    CompletableFuture<PreparedMessageHandle> preparation;

    synchronized (this) {
      if (!isOwner(session)) {
        return CompletableFuture.failedFuture(
            new IOException("Session no longer owns inbound transactions"));
      }

      if (packetId < 1 || packetId > 65535) {
        return CompletableFuture.failedFuture(
            new IOException("Invalid packet identifier"));
      }

      preparation = pending.get(packetId);
      if (preparation != null) {
        return preparation;
      }

      preparation = new CompletableFuture<>();
      pending.put(packetId, preparation);
    }

    CompletableFuture<PreparedMessageHandle> reserved = preparation;

    try {
      destination.prepareTransactionalMessage(message)
          .whenComplete((messageId, failure) -> {
            if (failure != null) {
              preparationFailed(packetId, reserved, failure);
            } else {
              reserved.complete(
                  new PreparedMessageHandle(destination, messageId));
            }
          });
    } catch (IOException | RuntimeException failure) {
      preparationFailed(packetId, reserved, failure);
    }

    return reserved;
  }

  private void preparationFailed(
      int packetId,
      CompletableFuture<PreparedMessageHandle> preparation,
      Throwable failure) {

    synchronized (this) {
      pending.remove(packetId, preparation);
    }

    preparation.completeExceptionally(failure);
  }

  /**
   * Commits the prepared message associated with a packet identifier.
   *
   * Concurrent or duplicate commit requests share the same completion.
   * The packet identifier remains reserved until acknowledged.
   *
   * An unknown identifier returns null, allowing the protocol to apply
   * its version-specific PUBREL handling.
   *
   * @param session the active session
   * @param packetId the packet identifier
   * @return the commit completion future, or null if not found
   */
  public CompletableFuture<Void> commit(
      SessionImpl session, int packetId) {

    CompletableFuture<PreparedMessageHandle> preparation;
    CompletableFuture<Void> completion;

    synchronized (this) {
      if (!isOwner(session)) {
        return CompletableFuture.failedFuture(
            new IOException("Session no longer owns inbound transactions"));
      }

      preparation = pending.get(packetId);
      if (preparation == null) {
        return null;
      }

      completion = committing.get(packetId);
      if (completion != null) {
        return completion;
      }

      completion = new CompletableFuture<>();
      committing.put(packetId, completion);
    }

    CompletableFuture<Void> reserved = completion;

    preparation.thenCompose(PreparedMessageHandle::commit)
        .whenComplete((ignored, failure) -> {
          if (failure != null) {
            reserved.completeExceptionally(failure);
          } else {
            reserved.complete(null);
          }
        });

    return reserved;
  }

  /**
   * Releases a successfully committed packet identifier after the
   * protocol acknowledgement boundary.
   *
   * The expected completion protects a reused packet identifier from
   * a delayed acknowledgement callback.
   *
   * @param session the active session
   * @param packetId the packet identifier
   * @param expected the expected commit completion
   * @return true if the packet identifier was released
   */
  public synchronized boolean acknowledge(
      SessionImpl session,
      int packetId,
      CompletableFuture<Void> expected) {

    if (!isOwner(session)
        || expected == null
        || committing.get(packetId) != expected
        || !expected.isDone()
        || expected.isCompletedExceptionally()
        || expected.isCancelled()) {
      return false;
    }

    committing.remove(packetId);
    pending.remove(packetId);
    return true;
  }

  /**
   * Returns the number of outstanding inbound transactions.
   *
   * Includes preparations and commits that have not yet been
   * acknowledged by the protocol.
   *
   * @return the number of reserved packet identifiers
   */
  public synchronized int size() {
    return pending.size();
  }

  /**
   * Permanently closes this logical session's transaction state.
   *
   * Outstanding preparations are allowed to complete before being
   * aborted. Transactions already committing are allowed to finish.
   *
   * No subsequent connection may attach to this state.
   *
   * Repeated calls return the original completion future, ensuring
   * that all callers observe the same cleanup result.
   *
   * Destination operations are performed outside the state monitor.
   * Callers must not synchronously wait from an engine scheduler.
   *
   * @return a future completed when all outstanding transaction
   *         cleanup operations have completed
   */
  public CompletableFuture<Void> closeAsync() {
    Map<Integer, CompletableFuture<PreparedMessageHandle>> outstanding;
    Map<Integer, CompletableFuture<Void>> activeCommits;
    CompletableFuture<Void> completion;

    synchronized (this) {
      if (closeCompletion != null) {
        return closeCompletion;
      }

      closed = true;
      owner = null;

      closeCompletion = new CompletableFuture<>();
      completion = closeCompletion;

      outstanding = new HashMap<>(pending);
      activeCommits = new HashMap<>(committing);

      pending.clear();
      committing.clear();
    }

    List<CompletableFuture<Void>> cleanup = new ArrayList<>();

    for (Map.Entry<Integer, CompletableFuture<PreparedMessageHandle>> entry
        : outstanding.entrySet()) {

      CompletableFuture<PreparedMessageHandle> preparation =
          entry.getValue();

      CompletableFuture<Void> commit =
          activeCommits.get(entry.getKey());

      if (commit != null) {
        cleanup.add(commit);
      } else {
        cleanup.add(
            preparation.handle((handle, failure) -> handle)
                .thenCompose(handle -> {
                  if (handle == null) {
                    return CompletableFuture.completedFuture(null);
                  }
                  return handle.abort();
                }));
      }
    }

    CompletableFuture.allOf(cleanup.toArray(CompletableFuture[]::new))
        .whenComplete((ignored, failure) -> {
          if (failure != null) {
            completion.completeExceptionally(failure);
          } else {
            completion.complete(null);
          }
        });

    return completion;
  }
}