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

package io.mapsmessaging.engine.destination.subscription;

import io.mapsmessaging.admin.SubscriptionControllerJMX;
import io.mapsmessaging.api.SubscribedEventManager;
import io.mapsmessaging.api.auth.DestinationAuthorisationCheck;
import io.mapsmessaging.api.features.DestinationMode;
import io.mapsmessaging.api.features.RetainHandler;
import io.mapsmessaging.auth.AuthManager;
import io.mapsmessaging.auth.ServerPermissions;
import io.mapsmessaging.dto.rest.session.SubscriptionContextDTO;
import io.mapsmessaging.dto.rest.session.SubscriptionInformationDTO;
import io.mapsmessaging.dto.rest.session.SubscriptionStateDTO;
import io.mapsmessaging.engine.destination.DestinationFactory;
import io.mapsmessaging.engine.destination.DestinationFilter;
import io.mapsmessaging.engine.destination.DestinationImpl;
import io.mapsmessaging.engine.destination.DestinationManagerListener;
import io.mapsmessaging.engine.destination.subscription.impl.DestinationSubscription;
import io.mapsmessaging.engine.destination.subscription.modes.SubscriptionModeManager;
import io.mapsmessaging.engine.destination.subscription.set.DestinationSet;
import io.mapsmessaging.engine.destination.subscription.tasks.SubscriptionTask;
import io.mapsmessaging.engine.session.InboundTransactionState;
import io.mapsmessaging.engine.session.SessionContext;
import io.mapsmessaging.engine.session.SessionImpl;
import io.mapsmessaging.engine.session.persistence.SessionDetails;
import io.mapsmessaging.engine.tasks.Response;
import io.mapsmessaging.engine.tasks.SubscriptionResponse;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.security.access.Identity;
import io.mapsmessaging.security.authorisation.Permission;
import io.mapsmessaging.security.authorisation.ProtectedResource;
import lombok.Getter;
import lombok.NonNull;
import lombok.SneakyThrows;
import org.jetbrains.annotations.NotNull;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * This class simply manages the subscription to destination mapping. It also manages the wildcard subscriptions, the overlap between wildcard subscriptions and simple
 * subscriptions, the difference between queues, topics, shared subscriptions and filtered subscriptions.
 */
public class SubscriptionController implements DestinationManagerListener {

  private static final Logger logger = LoggerFactory.getLogger(SubscriptionController.class);

  private final DestinationFactory destinationManager;
  @Getter
  private final String sessionId;
  private final String uniqueSessionId;
  @Getter
  private final boolean isPersistent;

  private final SubscriptionControllerJMX subscriptionControllerJMX;

  private final Map<String, SubscriptionContext> contextMap;

  //
  // Structure of client based subscriptions mapped to a list of destinations
  //
  private final Map<String, DestinationSet> subscriptions;

  //
  // Flat list of subscriptions to destinations
  //
  private final Map<DestinationMode, SubscriptionModeManager> subscriptionModeManager;

  //
  // Session represents the remote client
  //
  private SessionImpl sessionImpl;
  private final AtomicReference<SessionImpl> destinationCacheOwner = new AtomicReference<>();
  private CompletableFuture<Void> hibernationCompletion;
  @Getter
  private final InboundTransactionState inboundTransactionState = new InboundTransactionState();
  @Getter
  private final io.mapsmessaging.engine.session.DeliveryStateCoordinator deliveryStateCoordinator =
      new io.mapsmessaging.engine.session.DeliveryStateCoordinator();

  private Identity identity;

  private Future<?> schedule;

  public SubscriptionController(SessionContext sessionContext, DestinationFactory destinationManager, Map<String, SubscriptionContext> contextMap) {
    this.sessionId = sessionContext.getId();
    this.destinationManager = destinationManager;
    this.contextMap = contextMap;
    uniqueSessionId = sessionContext.getUniqueId();
    subscriptions = new ConcurrentHashMap<>();
    subscriptionModeManager = constructModeManagers();
    identity = sessionContext.getSecurityContext().getIdentity();
    destinationManager.addListener(this);
    isPersistent = sessionContext.isPersistentSession();
    subscriptionControllerJMX = new SubscriptionControllerJMX(this);
  }

  public SubscriptionController(String sessionId, SessionDetails sessionDetails, DestinationFactory destinationManager, Map<String, SubscriptionContext> contextMap) {
    this.sessionId = sessionId;
    this.uniqueSessionId = sessionDetails.getUniqueId();
    this.identity = sessionDetails.getIdentity();
    this.destinationManager = destinationManager;
    this.contextMap = contextMap;
    subscriptions = new LinkedHashMap<>();
    subscriptionModeManager = constructModeManagers();

    destinationManager.addListener(this);
    isPersistent = true;
    int counter = 0;
    int total = contextMap.size();
    for (SubscriptionContext context : contextMap.values()) {
      try {
        addSubscription(context, true);
        counter++;
        logger.log(ServerLogMessages.SUBSCRIPTION_MGR_RELOAD, sessionId, context.getFilter(), counter, total);
      } catch (IOException e) {
        logger.log(ServerLogMessages.SUBSCRIPTION_MGR_FAILED, sessionId, context.getFilter(), e);
      }
    }
    subscriptionControllerJMX = new SubscriptionControllerJMX(this);
  }

  public void setDeliveryJournalPath(java.nio.file.Path path) {
    deliveryStateCoordinator.setPath(path);
    for (SubscriptionModeManager manager : subscriptionModeManager.values()) {
      manager.setDeliveryStateCoordinator(deliveryStateCoordinator);
    }
  }

  public java.util.concurrent.CompletableFuture<Void> acknowledgeRecoveredDelivery(
      io.mapsmessaging.storage.delivery.PacketIdDelivery delivery) {
    for (SubscriptionModeManager manager : subscriptionModeManager.values()) {
      CompletableFuture<Void> completion = manager.acknowledgeRecoveredDelivery(delivery);
      if (completion != null) {
        return completion;
      }
    }
    // Permanently removed subscriptions no longer hold interest in the delivery.
    return java.util.concurrent.CompletableFuture.completedFuture(null);
  }

  private Map<DestinationMode, SubscriptionModeManager> constructModeManagers(){
    Map<DestinationMode, SubscriptionModeManager> result = new LinkedHashMap<>();
    for(DestinationMode mode: DestinationMode.values()){
      result.put(mode, mode.getSubscriptionModeManager() );
    }
    return result;
  }

  public void shutdown(){
    closeInboundTransactions();
    logger.log(ServerLogMessages.SUBSCRIPTION_MGR_CLOSE, sessionId);
    destinationManager.removeListener(this);
    for(SubscriptionModeManager managers: subscriptionModeManager.values()){
      managers.shutdown();
    }
    subscriptions.clear();
    if (subscriptionControllerJMX != null) {
      subscriptionControllerJMX.close();
    }
  }

  public void close(boolean closeOnly) {
    closeInboundTransactions();
    logger.log(ServerLogMessages.SUBSCRIPTION_MGR_CLOSE, sessionId);
    destinationManager.removeListener(this);
    for(SubscriptionModeManager managers: subscriptionModeManager.values()){
      managers.close(closeOnly);
    }
    subscriptions.clear();
    contextMap.clear();
    if (subscriptionControllerJMX != null) {
      subscriptionControllerJMX.close();
    }
  }

  private void closeInboundTransactions() {
    inboundTransactionState.closeAsync().whenComplete((ignored, failure) -> {
      if (failure != null) {
        logger.log(ServerLogMessages.SUBSCRIPTION_MGR_FAILED, sessionId, "inbound transactions", failure);
      }
    });
  }

  /** Complete destination-serialized termination before releasing controller-owned structures. */
  public CompletableFuture<Void> closeAsync(boolean closeOnly) {
    logger.log(ServerLogMessages.SUBSCRIPTION_MGR_CLOSE, sessionId);
    destinationManager.removeListener(this);
    // The destination scheduler may execute a newly submitted task on its caller.
    // Do not submit from the session scheduler, or cleanup could occupy its only worker.
    return CompletableFuture.supplyAsync(() -> {
      List<CompletableFuture<Void>> tasks = new ArrayList<>();
      tasks.add(inboundTransactionState.closeAsync());
      for (SubscriptionModeManager manager : subscriptionModeManager.values()) {
        tasks.add(manager.closeAsync(closeOnly));
      }
      return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new));
    }, ForkJoinPool.commonPool()).thenCompose(completion -> completion)
        .thenRunAsync(() -> {
          subscriptions.clear();
          contextMap.clear();
          if (subscriptionControllerJMX != null) {
            subscriptionControllerJMX.close();
          }
        }, ForkJoinPool.commonPool());
  }

  /** Hibernation retains persistent subscriptions but serializes their state changes. */
  public synchronized CompletableFuture<Void> hibernateAllAsync() {
    if (hibernationCompletion != null) {
      return hibernationCompletion;
    }
    if (sessionImpl == null) {
      return CompletableFuture.completedFuture(null);
    }
    SessionImpl owner = sessionImpl;
    inboundTransactionState.detach(owner);
    sessionImpl = null;
    CompletableFuture<Void> completion = CompletableFuture.supplyAsync(() -> {
      List<CompletableFuture<Void>> tasks = new ArrayList<>();
      for (SubscriptionModeManager manager : subscriptionModeManager.values()) {
        tasks.add(manager.hibernateAsync());
      }
      return CompletableFuture.allOf(tasks.toArray(CompletableFuture[]::new));
    }, ForkJoinPool.commonPool()).thenCompose(waiting -> waiting);
    hibernationCompletion = completion;
    completion.whenComplete((ignored, failure) -> {
      if (failure != null) {
        synchronized (SubscriptionController.this) {
          if (hibernationCompletion == completion) {
            inboundTransactionState.attach(owner);
            sessionImpl = owner;
            hibernationCompletion = null;
          }
        }
      }
    });
    return completion;
  }

  public boolean isHibernating() {
    return sessionImpl == null;
  }

  /**
   * Simply add an incoming subscription, this will create a new subscription or an update
   *
   * @param context new subscription context to add
   * @return SubscribedEventManager  with the new event manager
   * @throws IOException if the add subscription failed, typically this is fatal since it means the server can not allocate resources
   */
  public SubscribedEventManager addSubscription(SubscriptionContext context) throws IOException {
    return addSubscription(context, false);
  }

  /**
   * Now scan the destinations that this subscription had and remove any context, if its the last context then we need to delete and close the subscription and all data
   *
   * @param id the specific subscription id used to create the subscription, could be the destination name or an alias
   * @return true if there was such a subscription to start with else false if unable to locate the subscription
   */
  public boolean delSubscription(String id) {
    if (id.startsWith("$share/")) {
      int separator = id.indexOf('/', "$share/".length());
      if (separator > "$share/".length()) {
        String group = id.substring("$share/".length(), separator);
        String filter = id.substring(separator + 1);
        for (SubscriptionContext context : contextMap.values()) {
          if (context.isSharedSubscription() && group.equals(context.getSharedName()) && filter.equals(context.getFilter())) {
            return removeSubscriptionByNamespace(context.getKey());
          }
        }
      }
      return false;
    }
    // The destination namespace remains the primary subscription identity.
    if (removeSubscriptionByNamespace(id)) {
      return true;
    }

    // Preserve historical alias removal without changing how subscriptions are indexed.
    // Resolve an alias to the already-registered namespace, then use the usual removal.
    String namespace = null;
    for (SubscriptionContext context : contextMap.values()) {
      if (id.equals(context.getAlias())) {
        String candidate = context.getKey();
        if (namespace != null && !namespace.equals(candidate)) {
          return false; // Ambiguous alias: never remove an arbitrary destination.
        }
        namespace = candidate;
      }
    }
    return namespace != null && removeSubscriptionByNamespace(namespace);
  }

  private boolean removeSubscriptionByNamespace(String namespace) {
    boolean found = false;
    for (SubscriptionModeManager manager : subscriptionModeManager.values()) {
      if (manager.delSubscription(namespace, subscriptions, this)) {
        found = true;
        String prefix = manager.getMode().getNamespace();
        String key = namespace.startsWith(prefix) ? namespace : prefix + namespace;
        contextMap.remove(key);
      }
    }
    return found;
  }

  /**
   * Called when a new destination is created, we see if any wildcards match the new destination
   */
  @Override
  public void created(DestinationImpl destinationImpl) {
    if(canAccess(destinationImpl, destinationImpl.getResourceType().getName(), ServerPermissions.SUBSCRIBE)) {
      for (SubscriptionModeManager managers : subscriptionModeManager.values()) {
        managers.created(this, destinationImpl, subscriptions.values());
      }
    }
  }

  /**
   * It is assumed that the deletion of the destination and its resource that ALL persistent data is deleted We simply clean up our structure here
   */
  @Override
  public void deleted(DestinationImpl destinationImpl) {
    deleted(destinationImpl, false);
  }

  @Override
  public void deleted(DestinationImpl destinationImpl, boolean preserveSubscriptions) {
    SessionImpl owner = destinationCacheOwner.get();
    if (owner != null) {
      owner.destinationDeleted(destinationImpl);
    }
    for(SubscriptionModeManager managers: subscriptionModeManager.values()){
      managers.deleted(destinationImpl, subscriptions, preserveSubscriptions);
    }
  }

  /** The existing destination listener also invalidates the active API session's cached handles. */
  public void attachDestinationCacheOwner(SessionImpl owner) {
    destinationCacheOwner.set(owner);
  }

  public void detachDestinationCacheOwner(SessionImpl owner) {
    destinationCacheOwner.compareAndSet(owner, null);
  }

  public synchronized void hibernateAll() {
    if (sessionImpl != null) {
      inboundTransactionState.detach(sessionImpl);
      sessionImpl = null;
      for(SubscriptionModeManager managers: subscriptionModeManager.values()){
        managers.hibernate();
      }
    }
  }

  public synchronized void wake(SessionImpl sessionImpl) {
    if (schedule != null) {
      schedule.cancel(false);
    }
    if (this.sessionImpl == null) {
      inboundTransactionState.attach(sessionImpl);
      this.sessionImpl = sessionImpl;
      hibernationCompletion = null;
      identity = sessionImpl.getSecurityContext().getIdentity();
    }
  }

  public SubscribedEventManager wake(SessionImpl sessionImpl, DestinationImpl destination) {
    for(SubscriptionModeManager managers: subscriptionModeManager.values()){
      SubscribedEventManager manager = managers.wake(sessionImpl, destination);
      if (manager != null) {
        return manager;
      }
    }
    return null;
  }

  public void wakeAll(SessionImpl sessionImpl) {
    wake(sessionImpl);
    if (this.sessionImpl != null) {
      for (SubscriptionModeManager managers : subscriptionModeManager.values()) {
        managers.wakeAll(sessionImpl);
      }
    }
  }

  private void queueRetainedMessage(DestinationImpl destinationImpl, Subscription subscription) throws IOException {
    if (subscription.getContext() != null && !subscription.getContext().getRetainHandler().equals(RetainHandler.DO_NOT_SEND)) {
      Long retainedId = destinationImpl.getRetainedIdentifier();
      if (retainedId != null && !subscription.isHibernating()) {
        io.mapsmessaging.api.message.Message message = destinationImpl.getMessage(retainedId);
        if (message != null) {
          subscription.registerRetainedReplay(message);
        }
      }
    }
  }

  public Subscription createSchemaSubscription(@NonNull @NotNull SubscriptionContext context, @NonNull @NotNull DestinationImpl destinationImpl) throws IOException {
    SubscriptionBuilder builder = SubscriptionFactory.getInstance().getBuilder(destinationImpl, context, false); // Schema subscriptions have no persistence
    Subscription subscription = builder.construct(sessionImpl, sessionId, uniqueSessionId, context.getAllocatedId());
    updateSubscriptionManager(context, destinationImpl, subscription);
    return subscription;
  }

  public Subscription createSubscription(@NonNull @NotNull SubscriptionContext context, @NonNull @NotNull DestinationImpl destinationImpl) throws IOException {
    SubscriptionBuilder builder = SubscriptionFactory.getInstance().getBuilder(destinationImpl, context, isPersistent);
    Subscription subscription = builder.construct(sessionImpl, sessionId, uniqueSessionId, context.getAllocatedId());
    if (!context.isReplaced() || context.getRetainHandler().equals(RetainHandler.SEND_ALWAYS)) {
      queueRetainedMessage(destinationImpl, subscription);
    }
    updateSubscriptionManager(context, destinationImpl, subscription);
    return subscription;
  }

  public Subscription createBrowserSubscription(@NonNull @NotNull SubscriptionContext context, @NonNull @NotNull DestinationSubscription parent, @NonNull @NotNull DestinationImpl destinationImpl) throws IOException {
    SubscriptionBuilder builder = SubscriptionFactory.getInstance().getBrowserBuilder(destinationImpl, context, parent);
    return builder.construct(sessionImpl, sessionId, uniqueSessionId, context.getAllocatedId());
  }

  protected void updateSubscriptionManager(@NonNull @NotNull SubscriptionContext context, DestinationImpl destinationImpl,  Subscription subscription){
    subscription.setDeliveryStateCoordinator(deliveryStateCoordinator);
    subscriptionModeManager.get(context.getDestinationMode()).add(subscription, destinationImpl);
  }

  @SuppressWarnings("java:S1452")
  public Future<?> getTimeout() {
    return schedule;
  }

  public void setTimeout(Future<?> newSchedule) {
    if (schedule != null && !schedule.isCancelled()) {
      schedule.cancel(true);
    }
    schedule = newSchedule;
  }

  public Map<String, SubscriptionContext> getSubscriptions() {
    return Collections.unmodifiableMap(contextMap);
  }

  public Subscription get(DestinationImpl destination) {
    return subscriptionModeManager.get(DestinationMode.NORMAL).get(destination);
  }

  public Subscription get(DestinationImpl destination, SubscriptionContext context) {
    return subscriptionModeManager.get(context.getDestinationMode()).get(destination, context);
  }

  public Subscription remove(DestinationImpl destination) {
    return subscriptionModeManager.get(DestinationMode.NORMAL).remove(destination);
  }

  public Subscription remove(DestinationImpl destination, SubscriptionContext context) {
    return subscriptionModeManager.get(context.getDestinationMode()).remove(destination, context);
  }

  public Subscription getSchema(DestinationImpl destination) {
    return  subscriptionModeManager.get(DestinationMode.SCHEMA).get(destination);
  }

  public Subscription removeSchema(DestinationImpl destination) {
    return subscriptionModeManager.get(DestinationMode.SCHEMA).remove(destination);
  }

  public void hibernateSubscription(String subscriptionId) {
    for (SubscriptionModeManager managers : subscriptionModeManager.values()) {
      managers.hibernateSubscription(subscriptionId);
    }
  }

  @SneakyThrows
  private SubscribedEventManager addSubscription(SubscriptionContext context, boolean isReload) throws IOException {
    SubscribedEventManager subscription = null;
    String filter = context.getFilter();
    if (!subscriptions.containsKey(context.getKey())) {
      if (!context.containsWildcard()) {
        CompletableFuture<DestinationImpl> future = destinationManager.findOrCreate(filter, context.getAuthCheck());
        if (future == null && filter.toLowerCase().startsWith("$sys")) {
          future = destinationManager.find("$SYS/notImplemented");
        }
        if (future != null) {
          future.get();
        }
      }

      DestinationFilter destinationFilter = name -> DestinationSet.matches(context, name);
      DestinationSet destinationSet = new DestinationSet(context, destinationManager.get(destinationFilter));
      List<DestinationImpl> authorisedSet = new ArrayList<>();

      for(DestinationImpl destination:destinationSet) {
        DestinationAuthorisationCheck check = context.getAuthCheck();
        if(check == null || check.check(destination.getFullyQualifiedNamespace(), destination.getResourceType(), false)){
          authorisedSet.add(destination);
        }
      }
      destinationSet.clear();
      destinationSet.addAll(authorisedSet);
      if (isQueueBrowser(context, destinationSet)) {
        return createTransientBrowser(context, destinationSet);
      }
      subscriptions.put(context.getKey(), destinationSet);
      //
      // Now compare the active subscription destinations with the ones in this new subscriptionSet
      //
      if (!destinationSet.isEmpty()) {
        SubscriptionModeManager modeManager = subscriptionModeManager.get(context.getDestinationMode());
        try {
          subscription = modeManager.processSubscriptions(this, context, destinationSet, isReload);
        } catch (IOException e) {
          logger.log(ServerLogMessages.SUBSCRIPTION_MGR_FAILED, sessionId, context.getFilter(), e);
        }
      }
    } else {
      isReload = true;
      DestinationSet destinationSet = subscriptions.get(context.getKey());
      if (destinationSet != null && !destinationSet.isEmpty()) {
        if (isQueueBrowser(context, destinationSet)) {
          return createTransientBrowser(context, destinationSet);
        }
        SubscriptionModeManager modeManager = subscriptionModeManager.get(context.getDestinationMode());
        try {
          subscription = modeManager.processSubscriptions(this, context, destinationSet, isReload);
        } catch (IOException e) {
          logger.log(ServerLogMessages.SUBSCRIPTION_MGR_FAILED, sessionId, context.getFilter(), e);
        }
      }
    }
    if (!isReload) {
      contextMap.put(context.getKey(), context);
    }
    return subscription;
  }

  private boolean isQueueBrowser(SubscriptionContext context, DestinationSet destinationSet) {
    return context.isBrowser() && destinationSet.size() == 1 && destinationSet.iterator().next().getResourceType().isQueue();
  }

  private SubscribedEventManager createTransientBrowser(SubscriptionContext context, DestinationSet destinationSet) throws IOException {
    DestinationImpl destination = destinationSet.iterator().next();
    DestinationSubscription parent = destination.getSubscription(destination.getFullyQualifiedNamespace());
    if (parent == null) {
      throw new IOException("Unable to locate the base queue subscription for " + destination.getFullyQualifiedNamespace());
    }
    Future<Response> future = destination.submit(new SubscriptionTask(this, context, destination, new AtomicLong(1)));
    try {
      Response response = future.get();
      if (response instanceof SubscriptionResponse subscriptionResponse) {
        return subscriptionResponse.getSubscription();
      }
      throw new IOException("Browser subscription returned an invalid response for " + destination.getFullyQualifiedNamespace());
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted while creating browser subscription for " + destination.getFullyQualifiedNamespace(), e);
    } catch (ExecutionException e) {
      throw new IOException("Unable to create browser subscription for " + destination.getFullyQualifiedNamespace(), e.getCause());
    }
  }

  public SubscriptionInformationDTO getSubscriptionInformation() {
    SubscriptionInformationDTO dto = new SubscriptionInformationDTO();
    dto.setHibernated(isHibernating());
    dto.setPersistent(isPersistent);
    dto.setSessionId(sessionId);
    dto.setUniqueId(uniqueSessionId);
    List<SubscriptionContextDTO> subscriptionList = new ArrayList<>();
    for(SubscriptionContext context : contextMap.values()) {
      subscriptionList.add(context.getDetails());
    }
    dto.setSubscriptionContextList(subscriptionList);

    List<SubscriptionStateDTO> stateList = new ArrayList<>();
    for(SubscriptionModeManager managers: subscriptionModeManager.values()){
      stateList.addAll(managers.getDetails());
    }
    dto.setSubscriptionStateList(stateList);
    return dto;
  }

  private boolean canAccess(DestinationImpl destination, String type, Permission permission) {
    if(identity == null){
      return true; // no auth
    }
    ProtectedResource protectedResource = new ProtectedResource(type, destination.getFullyQualifiedNamespace(), null);
    return AuthManager.getInstance().canAccess(identity, permission, protectedResource);
  }

}
