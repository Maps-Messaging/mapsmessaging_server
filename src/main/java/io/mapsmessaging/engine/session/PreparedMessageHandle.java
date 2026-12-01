package io.mapsmessaging.engine.session;

import io.mapsmessaging.api.Destination;

import java.util.concurrent.CompletableFuture;

/**
 * Identifies a prepared message owned by a destination.
 *
 * The handle contains no message payload and does not allocate
 * a general-purpose transaction.
 */
public record PreparedMessageHandle(
    Destination destination,
    long messageId) {

  public CompletableFuture<Void> commit() {
    return destination.commitTransactionalMessage(messageId);
  }

  public CompletableFuture<Void> abort() {
    return destination.abortTransactionalMessage(messageId);
  }
}