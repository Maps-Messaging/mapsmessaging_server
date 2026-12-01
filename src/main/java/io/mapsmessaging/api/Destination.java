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

package io.mapsmessaging.api;

import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.auth.AuthManager;
import io.mapsmessaging.auth.ServerPermissions;
import io.mapsmessaging.engine.destination.BaseDestination;
import io.mapsmessaging.engine.destination.DestinationImpl;
import io.mapsmessaging.engine.schema.Schema;
import io.mapsmessaging.engine.schema.SchemaManager;
import io.mapsmessaging.engine.session.security.SecurityContext;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.schemas.config.SchemaConfig;
import io.mapsmessaging.security.authorisation.ProtectedResource;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

/**
 * Generic destination class
 */
public class Destination implements BaseDestination {

  private static final Logger logger = LoggerFactory.getLogger(Destination.class);

  protected final DestinationImpl destinationImpl;
  protected final SecurityContext securityContext;
  protected final ProtectedResource protectedResource;

  Destination(@NonNull @NotNull DestinationImpl impl, SecurityContext context) {
    destinationImpl = impl;
    this.securityContext = context;
    protectedResource = new ProtectedResource(impl.getResourceType().getName(), impl.getFullyQualifiedNamespace(), null);
  }

  public boolean isClosed(){
    return destinationImpl.isClosed();
  }

  @Override
  public int storeMessage(@NonNull @NotNull Message message) throws IOException {
    prepareMessage(message);
    return destinationImpl.storeMessage(message);
  }

  /** Store and forward using the asynchronous engine path, with the same publish checks. */
  public CompletableFuture<Integer> storeMessageAsync(@NonNull @NotNull Message message) throws IOException {
    prepareMessage(message);
    return destinationImpl.storeMessageAsync(message);
  }

  //<editor-fold desc="Single-message transactional publishing">

  /**
   * Prepares a single message for subsequent transactional publication without
   * allocating a general-purpose transaction.
   *
   * The destination takes ownership of the stored message. The message remains
   * invisible to subscribers and does not affect retained publication until
   * explicitly committed.
   *
   * The caller must retain the returned message identifier and subsequently
   * commit or abort the prepared message. Identifiers are specific to this
   * destination.
   *
   * Storage is performed asynchronously by the destination resource scheduler.
   * Callers must not synchronously wait for completion from an engine scheduler.
   *
   * Prepared messages are not recovered across server restarts.
   *
   * @param message the message to prepare
   * @return a future containing the full 64-bit stored message identifier,
   *         completed after storage and transactional ownership registration
   * @throws IOException if publication authorisation or initial validation fails
   */
  public CompletableFuture<Long> prepareTransactionalMessage(
      @NonNull @NotNull Message message) throws IOException {
    if (message.isBound()) {
      throw new IOException("Message is bound to another destination, can not loop events");
    }

    if (AuthManager.getInstance().isAuthorisationEnabled()) {
      ProtectedResource resource = new ProtectedResource(
          getResourceType().getName(),
          getResourceType().getName(),
          null);

      if (!AuthManager.getInstance().canAccess(
          securityContext.getIdentity(), ServerPermissions.PUBLISH, resource)) {
        throw new TransactionException(
            "You don't have permission to start transactions on this resource");
      }
    }

    if (destinationImpl.getSchema() != null) {
      message.setSchemaId(destinationImpl.getSchema().getUniqueId());
    }

    return destinationImpl.prepareTransactionalMessage(message);
  }

  /**
   * Commits a previously prepared single-message transaction.
   *
   * The destination transfers transactional ownership to the appropriate
   * subscription, delayed delivery or retained publication ownership.
   * The payload is not stored again.
   *
   * Repeated commits must not publish the message more than once.
   * The caller should release its transaction handle only after successful
   * completion.
   *
   * The operation is asynchronous and coordinates the destination resource
   * and subscription schedulers without synchronously waiting between them.
   *
   * @param messageId the identifier returned by prepareTransactionalMessage
   * @return a future completed when the ownership transition succeeds,
   *         or completed exceptionally if the operation fails
   */
  public CompletableFuture<Void> commitTransactionalMessage(long messageId) {
    return destinationImpl.commitTransactionalMessage(messageId);
  }

  /**
   * Aborts a previously prepared single-message transaction.
   *
   * Transactional ownership is released without publishing the message.
   * The stored payload is removed when no other ownership remains.
   *
   * Repeated aborts are safe. Aborting an already committed message must
   * not revoke subscriber, delayed delivery or retained ownership.
   *
   * Callers must abort outstanding prepared messages when their owning
   * session is permanently closed, expired or reset. A temporary persistent
   * session disconnection does not require an abort.
   *
   * The operation is asynchronous and must not be synchronously awaited
   * from an engine scheduler.
   *
   * @param messageId the identifier returned by prepareTransactionalMessage
   * @return a future completed when transactional ownership is released,
   *         or completed exceptionally if the operation fails
   */
  public CompletableFuture<Void> abortTransactionalMessage(long messageId) {
    return destinationImpl.abortTransactionalMessage(messageId);
  }

  //</editor-fold>

  private void prepareMessage(Message message) throws IOException {
    if(destinationImpl.getSchema() != null) {
      // Ensure the schema is applied to the incoming message
      String schemaId = destinationImpl.getSchema().getUniqueId();
      if (schemaId.equals(SchemaManager.DEFAULT_RAW_UUID.toString())) {
        try {
          SchemaConfig schemaConfig = SchemaManager.getInstance().locateSchema(destinationImpl.getFullyQualifiedNamespace());
          if (schemaConfig != null && !schemaConfig.getUniqueId().equals(SchemaManager.DEFAULT_RAW_UUID.toString())) {
            destinationImpl.updateSchema(schemaConfig, null);
          }
        }
        catch(Throwable t) {
          logger.log(ServerLogMessages.DESTINATION_ERROR_SETTING_SCHEMA, destinationImpl.getFullyQualifiedNamespace(), t);
        }
      }
      message.setSchemaId(destinationImpl.getSchema().getUniqueId());
    }

    if(message.isRetain()){
      if (!AuthManager.getInstance().canAccess(securityContext.getIdentity(), ServerPermissions.RETAIN, protectedResource)) {
        throw new IOException("You don't have permission to publish retain events to this resource");
      }
    }
    else {
      if (!AuthManager.getInstance().canAccess(securityContext.getIdentity(), ServerPermissions.PUBLISH, protectedResource)) {
        throw new IOException("You don't have permission to publish to this resource");
      }
    }
  }

  @Override
  public String getFullyQualifiedNamespace() {
    return destinationImpl.getFullyQualifiedNamespace();
  }

  public long getStoredMessages() throws IOException {
    return destinationImpl.getStoredMessages();
  }

  public DestinationType getResourceType() {
    return destinationImpl.getResourceType();
  }

  public Message getRetained() throws IOException {
    Long retainedId = destinationImpl.getRetainedIdentifier();
    return retainedId == null ? null : destinationImpl.getMessage(retainedId);
  }

  public Schema getSchema(){
    return destinationImpl.getSchema();
  }

  public void updateSchema(SchemaConfig schemaConfig, Message message) throws IOException {
    destinationImpl.updateSchema(schemaConfig, message);
  }
}