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

package io.mapsmessaging.engine.destination;

import io.mapsmessaging.api.features.ClientAcknowledgement;
import io.mapsmessaging.api.features.CreditHandler;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.dto.rest.config.destination.DestinationConfigDTO;
import io.mapsmessaging.dto.rest.config.destination.MessageOverrideDTO;
import io.mapsmessaging.engine.audit.AuditEvent;
import io.mapsmessaging.engine.destination.subscription.SubscriptionContext;
import io.mapsmessaging.engine.destination.subscription.builders.CommonSubscriptionBuilder;
import io.mapsmessaging.engine.destination.subscription.builders.QueueSubscriptionBuilder;
import io.mapsmessaging.engine.destination.tasks.ShutdownPhase1Task;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.security.uuid.UuidGenerator;
import io.mapsmessaging.utilities.threads.tasks.SingleConcurrentTaskScheduler;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ExecutionException;
import java.util.function.Supplier;

public class DestinationManagerPipeline {

  private final Map<String, DestinationImpl> destinationList;
  // Accessed only by the stripe. Reserve the namespace through logical teardown, not deferred cleanup of the old UUID directory.
  private final Map<String, PendingDeletion> pendingDeletions = new HashMap<>();
  private final Logger logger = LoggerFactory.getLogger(DestinationManagerPipeline.class);
  private final DestinationConfigDTO rootPath;
  private final Map<String, DestinationConfigDTO> properties;
  private final DestinationUpdateManager destinationManagerListeners;
  private final ExecutorService taskScheduler;


  DestinationManagerPipeline(DestinationConfigDTO rootPath, Map<String, DestinationConfigDTO> properties, DestinationUpdateManager destinationManagerListeners) {
    this.rootPath = rootPath;
    this.properties = properties;
    this.destinationManagerListeners = destinationManagerListeners;
    taskScheduler = new SingleConcurrentTaskScheduler("DestinationManagerPipeline");
    destinationList = new LinkedHashMap<>();
  }

  public synchronized void put(DestinationImpl destinationImpl) {
    destinationList.put(destinationImpl.getFullyQualifiedNamespace(), destinationImpl);
  }

  public CompletableFuture<DestinationImpl> create(@NonNull @NotNull String name, @NonNull @NotNull DestinationType destinationType) {
    CompletableFuture<DestinationImpl> future = new CompletableFuture<>();
    Callable<DestinationImpl> task = () -> {
      try {
        if (deferLookup(name, future, () -> create(name, destinationType))) {
          return null;
        }
        DestinationImpl result = destinationList.get(name);
        if (result == null) {
          result = createInternal(name, destinationType);
        }
        future.complete(result);
        return result;
      } catch (IOException | RuntimeException e) {
        future.completeExceptionally(e);
      }
      return null;
    };
    try {
      taskScheduler.submit(task);
    } catch (RuntimeException failure) {
      future.completeExceptionally(failure);
    }
    return future;
  }

  public CompletableFuture<DestinationImpl> delete(@NonNull @NotNull DestinationImpl destination) {
    return delete(destination, false);
  }

  CompletableFuture<DestinationImpl> delete(DestinationImpl destination, boolean preserveSubscriptions) {
    CompletableFuture<DestinationImpl> future = new CompletableFuture<>();
    try {
      taskScheduler.submit(() -> beginDelete(destination, preserveSubscriptions, future));
    } catch (RuntimeException failure) {
      future.completeExceptionally(failure);
    }
    return future;
  }

  public CompletableFuture<DestinationImpl> find(String name) {
    CompletableFuture<DestinationImpl> future = new CompletableFuture<>();
    Callable<Void> task = () -> {
      if (!deferLookup(name, future, () -> find(name))) {
        future.complete(destinationList.get(name));
      }
      return null;
    };
    try {
      taskScheduler.submit(task);
    } catch (RuntimeException failure) {
      future.completeExceptionally(failure);
    }
    return future;
  }

  private boolean deferLookup(String name, CompletableFuture<DestinationImpl> future, Supplier<CompletableFuture<DestinationImpl>> lookup) {
    PendingDeletion pending = pendingDeletions.get(name);
    if (pending == null) {
      return false;
    }
    pending.completion().thenComposeAsync(ignored -> lookup.get()).whenComplete((value, failure) -> complete(future, value, failure));
    return true;
  }

  private static <T> void complete(CompletableFuture<T> future, T value, Throwable failure) {
    if (failure == null) {
      future.complete(value);
    } else {
      future.completeExceptionally(failure);
    }
  }

  public synchronized CompletableFuture<Integer> size() {
    CompletableFuture<Integer> future = new CompletableFuture<>();
    Callable<Void> task = () -> {
      future.complete(destinationList.size());
      return null;
    };
    taskScheduler.submit(task);
    return future;
  }


  public CompletableFuture<Void> start() {
    CompletableFuture<Void> future = new CompletableFuture<>();
    Callable<Void> task = () -> {
      startInternal();
      future.complete(null);
      return null;
    };
    taskScheduler.submit(task);
    return future;
  }


  public CompletableFuture<Boolean> stop() {
    CompletableFuture<Boolean> future = new CompletableFuture<>();
    try {
      taskScheduler.submit(() -> {
        CompletableFuture<?>[] deletions = pendingDeletions.values().stream().map(PendingDeletion::completion).toArray(CompletableFuture[]::new);
        CompletableFuture.allOf(deletions).whenCompleteAsync((ignored, failure) -> {
          try {
            taskScheduler.submit(() -> {
              try {
                stopInternal();
                complete(future, true, failure);
              } catch (RuntimeException exception) {
                logger.log(ServerLogMessages.DESTINATION_MANAGER_EXCEPTION_ON_STOP, exception);
                future.completeExceptionally(exception);
              }
            });
          } catch (RuntimeException exception) {
            future.completeExceptionally(exception);
          }
        });
      });
    } catch (RuntimeException failure) {
      future.completeExceptionally(failure);
    }
    return future;
  }

  public CompletableFuture<Map<String, DestinationImpl>> copy(DestinationFilter filter, Map<String, DestinationImpl> response) {
    CompletableFuture<Map<String, DestinationImpl>> future = new CompletableFuture<>();
    Callable<Void> task = () -> {
      try {
        future.complete(copyInternal(filter, response));
      } catch (Exception e) {
        // todo log this
        future.completeExceptionally(e);
      }
      return null;
    };
    taskScheduler.submit(task);
    return future;
  }

  private DestinationImpl createInternal(@NonNull @NotNull String name, @NonNull @NotNull DestinationType destinationType) throws IOException {
    DestinationImpl destinationImpl = destinationList.get(name);
    if (destinationImpl == null) {
      UUID destinationUUID = UuidGenerator.getInstance().generate();
      DestinationConfigDTO pathManager = rootPath;
      String namespace = "";
      for (Map.Entry<String, DestinationConfigDTO> entry : properties.entrySet()) {
        if (matchesNamespace(name, entry.getKey()) &&
            namespace.length() < entry.getKey().length()) {
          pathManager = entry.getValue();
          namespace = entry.getKey();
        }
      }
      MessageOverrideDTO messageOverrides = MessageOverrides.resolve(name, properties);
      if (destinationType.isTemporary()) {
        destinationImpl = new TemporaryDestination(name, pathManager, destinationUUID, destinationType, messageOverrides);
      } else {
        destinationImpl = new DestinationImpl(name, pathManager, destinationUUID, destinationType, messageOverrides);
      }
      logger.log(AuditEvent.DESTINATION_CREATED, destinationImpl.getFullyQualifiedNamespace());

      destinationList.put(destinationImpl.getFullyQualifiedNamespace(), destinationImpl);
    }

    //-------------------------------------------------------------------------------------
    // We have a divergence here, if we have a Queue then we need to start storing messages
    // even if we have no subscriptions. This is different to Topics since we only store
    // messages when we have subscriptions.
    //-------------------------------------------------------------------------------------
    if (destinationType.isQueue()) {
      SubscriptionContext context = new SubscriptionContext(name);
      context.setAcknowledgementController(ClientAcknowledgement.INDIVIDUAL);
      context.setCreditHandler(CreditHandler.CLIENT);
      context.setAlias(name);
      context.setAllowOverlap(false);
      context.setReceiveMaximum(0);
      context.setQualityOfService(QualityOfService.AT_LEAST_ONCE);
      context.setSharedName(name);
      CommonSubscriptionBuilder builder = new QueueSubscriptionBuilder(destinationImpl, context);
      builder.construct(null, name, name, context.getAllocatedId());
    }

    //
    // let the listeners know there is a new destination
    //
    destinationManagerListeners.created(destinationImpl);
    logger.log(ServerLogMessages.DESTINATION_MANAGER_CREATED_TOPIC, name);
    return destinationImpl;
  }

  static boolean matchesNamespace(String name, String namespace) {
    if (namespace.equals("/")) {
      return true;
    }
    if (!name.startsWith(namespace)) {
      return false;
    }
    return name.length() == namespace.length()
        || namespace.endsWith("/")
        || name.charAt(namespace.length()) == '/';
  }

  private void beginDelete(DestinationImpl destination, boolean preserveSubscriptions, CompletableFuture<DestinationImpl> future) {
    String namespace = destination.getFullyQualifiedNamespace();
    PendingDeletion existing = pendingDeletions.get(namespace);
    if (existing != null && existing.destination() == destination) {
      existing.completion().whenCompleteAsync((value, failure) -> complete(future, value, failure));
      return;
    }
    if (destinationList.get(namespace) != destination) {
      future.completeAsync(() -> null);
      return;
    }
    PendingDeletion pending = new PendingDeletion(destination, preserveSubscriptions, new CompletableFuture<>());
    destination.markDeleting();
    destinationList.remove(namespace);
    pendingDeletions.put(namespace, pending);
    pending.completion().whenCompleteAsync((value, failure) -> complete(future, value, failure));
    try {
      // The scheduler can execute a submitted task inline. Never drain a destination on the stripe or a caller's engine queue.
      Thread.startVirtualThread(() -> finishDelete(namespace, pending));
    } catch (RuntimeException failure) {
      pendingDeletions.remove(namespace, pending);
      destination.cancelDeletionRequest();
      destinationList.put(namespace, destination);
      CompletableFuture.runAsync(() -> pending.completion().completeExceptionally(failure));
    }
  }

  private void finishDelete(String namespace, PendingDeletion pending) {
    try {
      new ShutdownPhase1Task(pending.destination(), destinationManagerListeners, logger, pending.preserveSubscriptions()).call();
      taskScheduler.submit(() -> pendingDeletions.remove(namespace, pending)).get();
      logger.log(AuditEvent.DESTINATION_DELETED, namespace);
      pending.completion().complete(pending.destination());
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      failDeletion(namespace, pending, interrupted);
    } catch (ExecutionException failure) {
      failDeletion(namespace, pending, failure.getCause());
    } catch (Exception | Error failure) {
      failDeletion(namespace, pending, failure);
    }
  }

  private void failDeletion(String namespace, PendingDeletion pending, Throwable failure) {
    logger.log(ServerLogMessages.DESTINATION_MANAGER_DELETE_FAILED, failure, namespace);
    pending.completion().completeExceptionally(failure);
  }

  private record PendingDeletion(DestinationImpl destination, boolean preserveSubscriptions, CompletableFuture<DestinationImpl> completion) {}

  private void startInternal() {
    for (DestinationImpl destinationImpl : destinationList.values()) {
      try {
        destinationImpl.scanForOrphanedMessages();
      } catch (IOException e) {
        logger.log(ServerLogMessages.DESTINATION_MANAGER_STARTING, e);
      }
    }
  }


  private void stopInternal() {
    for (DestinationImpl destinationImpl : destinationList.values()) {
      try {
        destinationImpl.close();
      } catch (IOException e) {
        logger.log(ServerLogMessages.DESTINATION_MANAGER_STOPPING, e);
      }
    }
  }

  private Map<String, DestinationImpl> copyInternal(DestinationFilter filter, Map<String, DestinationImpl> response) {
    if (filter == null) {
      response.putAll(destinationList);
    } else {
      destinationList.forEach((s, destination) -> {
        if (filter.matches(s)) {
          response.put(s, destination);
        }
      });
    }
    return response;
  }

  public long getStorageSize() {
    long size =0;
    List<DestinationImpl> tmpList = new ArrayList<>(destinationList.values());
    for (DestinationImpl destinationImpl : tmpList) {
      try {
        size += destinationImpl.getStoredMessages();
      } catch (IOException e) {
        logger.log(ServerLogMessages.DESTINATION_MANAGER_STOPPING, e);
      }
    }
    return size;
  }

  public synchronized CompletableFuture<Integer> count(DestinationType type)  {
    CompletableFuture<Integer> future = new CompletableFuture<>();
    Callable<Void> task = () -> {
      int count =0;
      for(DestinationImpl destinationImpl : destinationList.values()) {
        if(destinationImpl.getResourceType().equals(type) &&
            !destinationImpl.getFullyQualifiedNamespace().contains("$SYS") &&
            !destinationImpl.getFullyQualifiedNamespace().contains("$SCHEMA") ) {
          count++;
        }
      }
      future.complete(count);
      return null;
    };
    taskScheduler.submit(task);
    return future;
  }

}
