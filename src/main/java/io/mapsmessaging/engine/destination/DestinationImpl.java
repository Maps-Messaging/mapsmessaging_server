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

import io.mapsmessaging.admin.DestinationJMX;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.destination.DestinationConfigDTO;
import io.mapsmessaging.dto.rest.config.destination.MessageOverrideDTO;
import io.mapsmessaging.dto.rest.session.SubscriptionStateDTO;
import io.mapsmessaging.engine.Constants;
import io.mapsmessaging.engine.destination.delayed.DelayedMessageManager;
import io.mapsmessaging.engine.destination.delayed.TransactionalMessageManager;
import io.mapsmessaging.engine.destination.subscription.DestinationSubscriptionManager;
import io.mapsmessaging.engine.destination.subscription.Subscribable;
import io.mapsmessaging.engine.destination.subscription.Subscription;
import io.mapsmessaging.engine.destination.subscription.impl.DestinationSubscription;
import io.mapsmessaging.engine.destination.subscription.impl.shared.SharedSubscriptionManager;
import io.mapsmessaging.engine.destination.subscription.impl.shared.SharedSubscriptionRegister;
import io.mapsmessaging.engine.destination.tasks.*;
import io.mapsmessaging.engine.resources.*;
import io.mapsmessaging.engine.schema.Schema;
import io.mapsmessaging.engine.schema.SchemaManager;
import io.mapsmessaging.engine.tasks.EngineTask;
import io.mapsmessaging.engine.tasks.FutureResponse;
import io.mapsmessaging.engine.tasks.LongResponse;
import io.mapsmessaging.engine.tasks.Response;
import io.mapsmessaging.engine.utils.FilePathHelper;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.schemas.config.SchemaConfig;
import io.mapsmessaging.utilities.collections.NaturalOrderedLongList;
import io.mapsmessaging.utilities.collections.bitset.BitSetFactory;
import io.mapsmessaging.utilities.collections.bitset.BitSetFactoryImpl;
import io.mapsmessaging.utilities.queue.EventReaperQueue;
import io.mapsmessaging.utilities.stats.StatsFactory;
import io.mapsmessaging.utilities.threads.SimpleTaskScheduler;
import io.mapsmessaging.utilities.threads.tasks.PriorityConcurrentTaskScheduler;
import io.mapsmessaging.utilities.threads.tasks.ThreadLocalContext;
import io.mapsmessaging.utilities.threads.tasks.ThreadStateContext;
import io.mapsmessaging.utilities.threads.tasks.PriorityTaskScheduler;
import io.mapsmessaging.utilities.threads.tasks.SingleConcurrentTaskScheduler;
import io.mapsmessaging.utilities.threads.tasks.TaskScheduler;
import lombok.Getter;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.function.Consumer;

/**
 * This class represents a mechanism for clients to publish to a known point, subscribe to this point and the complex mechanisms around that, including transactional publishing,
 * transactional subscribing, delayed publishing, statistics etc. It does not perform any of these operations it is basically a container for structures that do. As such this class
 * provides the API for all functions around subscribing and publishing to a single destination. It does not understand about other destinations or protocols etc, just what a
 * single destination needs to do.
 */
public class DestinationImpl implements BaseDestination {

  private static final Logger logger = LoggerFactory.getLogger(DestinationImpl.class);

  private static final String SUBSCRIPTIONS_KEY = "subscriptions";

  @Getter
  private static final DestinationGlobalStats globalStats = new DestinationGlobalStats(StatsFactory.getDefaultType());

  //<editor-fold desc="Global static final fields used by all destinations">
  public static final int TASK_QUEUE_PRIORITY_SIZE = 2;

  public static final String RESOURCE_TASK_KEY = "ResourceAccessKey";
  public static final String SUBSCRIPTION_TASK_KEY = "SubscriptionAccessKey";
  public static final int PUBLISH_PRIORITY = 0;
  public static final int DELETE_PRIORITY = 1;
  public static final int RETRIEVE_PRIORITY = 1;
  //</editor-fold>

  //<editor-fold desc="Destination specific fields">
  protected final DestinationSubscriptionManager subscriptionManager;
  protected final DestinationSubscriptionManager schemaSubscriptionManager;
  @Getter
  protected final BitSetFactory subscriptionBitsetFactory;
  private final SharedSubscriptionRegister sharedSubscriptionRegistry;
  private final RetainManager retainManager;

  protected final DestinationJMX destinationJMXBean;
  private final ScheduledFuture<?> reaperFuture;
  private final Object reaperLock = new Object();
  private final ReaperRetryQueue reaperRetries = new ReaperRetryQueue();
  private boolean reaperQueued;
  private boolean reaperRunning;
  private boolean reaperPending;

  private final PriorityTaskScheduler resourceTaskQueue;
  private final TaskScheduler subscriptionTaskQueue;

  private final DelayedMessageManager delayedMessageManager;
  private final TransactionalMessageManager transactionMessageManager;
  private final List<Long> pendingTransactionalMessages =
      new NaturalOrderedLongList(
          0, new BitSetFactoryImpl(Constants.BITSET_BLOCK_SIZE));
  // Guarded by pendingTransactionalMessages; entries exist only during ownership transitions.
  private final Map<Long, CompletableFuture<Void>> transactionalTransitions = new HashMap<>();
  /**
   * -- GETTER --
   *  Returns the stats object for this destination. All metrics about this destination are maintained in this class
   *
   */
  @Getter
  private final DestinationStats stats;

  @Getter
  private final EventReaperQueue completionQueue;

  @Getter
  private final ResourceStatistics resourceStatistics;
  private final Resource resource;
  private final DestinationType destinationType;

  private final MessageOverrideDTO messageOverrides;
  /**
   * -- GETTER --
   *  This returns the user supplied name for the destination
   *
   */
  @Getter
  private final String fullyQualifiedNamespace;       // This is the actual name of this resource within the servers namespace
  private final String fullyQualifiedDirectoryRoot;   // This is the physical root directory for all files associated with this destination

  private final ScheduledFuture<?> delayScheduler;

  @Getter
  private final Schema schema;
  private volatile boolean closed;
  private volatile boolean deleting;

  public boolean isClosed() {
    return closed || deleting;
  }

  void markDeleting() {
    deleting = true;
  }

  void cancelDeletionRequest() {
    deleting = false;
  }
  //</editor-fold>

  //<editor-fold desc="Constructors">

  /**
   * This constructor builds a destination from scratch, including all the meta data and other files required for a normal running destination
   *
   * @param name a client unique name to use for the destination, typically supplied via an API
   * @param pathManager the physical location to store the files for this destination
   * @param uuid a UUID that makes this destination a very unique entity
   * @param destinationType the type of resource that this destination represents
   * @throws IOException if, at anytime, the file system was unable to construct, read or write to the required files
   */
  public DestinationImpl(@NonNull @NotNull String name, @NonNull @NotNull DestinationConfigDTO pathManager, @NonNull @NotNull UUID uuid,
                         @NonNull @NotNull DestinationType destinationType) throws IOException {
    this(name, pathManager, uuid, destinationType, pathManager.getMessageOverride());
  }

  public DestinationImpl(@NonNull @NotNull String name, @NonNull @NotNull DestinationConfigDTO pathManager, @NonNull @NotNull UUID uuid,
                         @NonNull @NotNull DestinationType destinationType, MessageOverrideDTO messageOverrides) throws IOException {
    SchemaConfig config = SchemaManager.getInstance().locateSchema(name);
    if(config == null || config.getFormat().equalsIgnoreCase("raw")) {
      String configuredFormat = "raw";
      if (pathManager.getFormat() != null && pathManager.getFormat().getName() != null) {
        configuredFormat = pathManager.getFormat().getName();
      }
      config = SchemaManager.getInstance().getDefaultSchemaByName(configuredFormat);
    }
    schema = new Schema(config);
    this.messageOverrides = messageOverrides;
    this.fullyQualifiedNamespace = name;
    fullyQualifiedDirectoryRoot = computePath(pathManager, uuid);
    resourceTaskQueue = new PriorityConcurrentTaskScheduler(RESOURCE_TASK_KEY, TASK_QUEUE_PRIORITY_SIZE);
    subscriptionTaskQueue = new SingleConcurrentTaskScheduler(SUBSCRIPTION_TASK_KEY);
    this.destinationType = destinationType;
    subscriptionManager = new DestinationSubscriptionManager(name);
    schemaSubscriptionManager = new DestinationSubscriptionManager(name);
    resource = ResourceFactory.getInstance().create(new MessageExpiryHandler(this), name, pathManager, fullyQualifiedDirectoryRoot, uuid, destinationType, config);
    resource.getResourceProperties().setSchemaId(config.getUniqueId());
    retainManager = new RetainManager(isPersistent(), getPhysicalLocation());

    stats = new DestinationStats(StatsFactory.getDefaultType());
    resourceStatistics = new ResourceStatistics(resource, StatsFactory.getDefaultType());
    destinationJMXBean = new DestinationJMX(this, resourceTaskQueue, subscriptionTaskQueue);
    sharedSubscriptionRegistry = new SharedSubscriptionRegister();

    subscriptionBitsetFactory = DestinationStateManagerFactory.createSubscriptionFactory(this, true, SUBSCRIPTIONS_KEY);
    delayedMessageManager = DestinationStateManagerFactory.createDelayed(this, true, "delayed");
    delayScheduler = SimpleTaskScheduler.getInstance().scheduleAtFixedRate(new DelayProcessor(), 990, 1000, TimeUnit.MILLISECONDS);

    transactionMessageManager = DestinationStateManagerFactory.createTransaction(this, true, "transactions");
    closed = false;
    completionQueue = new EventReaperQueue();
    loadSchema();
    reaperFuture = queueReaper();
  }

  /**
   * This constructor is used during the restart of the server where a resource has already been found and loaded, we now continue with the loading of the other structures required
   * for the destionation to function correctly
   *
   * @param resource preloaded resource found during restart
   * @param destinationType the resource type detected during the reload
   * @throws IOException if, at any point, the underlying file structures are corrupt or unable to be used
   */
  public DestinationImpl(@NonNull @NotNull String name, @NonNull @NotNull String directory, @NonNull @NotNull Resource resource, @NonNull @NotNull DestinationType destinationType, MessageOverrideDTO messageOverrides)
      throws IOException {
    this.messageOverrides = messageOverrides;
    this.fullyQualifiedNamespace = name;
    fullyQualifiedDirectoryRoot = directory;
    resourceTaskQueue = new PriorityConcurrentTaskScheduler(RESOURCE_TASK_KEY, TASK_QUEUE_PRIORITY_SIZE);
    subscriptionTaskQueue = new SingleConcurrentTaskScheduler(SUBSCRIPTION_TASK_KEY);
    this.destinationType = destinationType;
    subscriptionManager = new DestinationSubscriptionManager(name);
    schemaSubscriptionManager = new DestinationSubscriptionManager(name);
    this.resource = resource;
    retainManager = new RetainManager(isPersistent(), getPhysicalLocation());
    stats = new DestinationStats(StatsFactory.getDefaultType());
    resourceStatistics = new ResourceStatistics(resource,StatsFactory.getDefaultType());
    destinationJMXBean = new DestinationJMX(this, resourceTaskQueue, subscriptionTaskQueue);
    sharedSubscriptionRegistry = new SharedSubscriptionRegister();
    schema = new Schema(SchemaManager.getInstance().getSchema(resource.getResourceProperties().getSchemaId()));
    completionQueue = new EventReaperQueue();
    if(resource.getResourceProperties().getSchemaId() == null){
      SchemaConfig config = SchemaManager.getInstance().getSchema(SchemaManager.DEFAULT_RAW_UUID);
      updateSchema(config, null);
    }
    else{
      loadSchema();
    }
    // Delayed Messages are automatically dealt with once the structure has been reloaded
    delayedMessageManager = DestinationStateManagerFactory.createDelayed(this, true, "delayed");
    delayScheduler = SimpleTaskScheduler.getInstance().scheduleAtFixedRate(new DelayProcessor(), 990, 1000, TimeUnit.MILLISECONDS);
    subscriptionBitsetFactory = DestinationStateManagerFactory.createSubscriptionFactory(this, true, SUBSCRIPTIONS_KEY);
    transactionMessageManager = DestinationStateManagerFactory.createTransaction(this, true, "transactions");
    rollbackTransactionsOnReload();
    closed = false;
    reaperFuture = queueReaper();
  }

  /**
   * This constructor is only used for internal topics, typically $SYS topics and as such have a limited feature set, like no delayed publishing, no transactional publishing and
   * things like that, they are simply in memory resources that manage the system statistics
   *
   * @param name of the destination
   * @param destinationType the type of the destination
   */
  public DestinationImpl(@NonNull @NotNull String name, @NonNull @NotNull DestinationType destinationType) throws IOException {
    schema = new Schema(SchemaManager.getInstance().locateSchema(name));
    this.fullyQualifiedNamespace = name;
    messageOverrides = null;
    fullyQualifiedDirectoryRoot = "";
    resourceTaskQueue = new PriorityConcurrentTaskScheduler(RESOURCE_TASK_KEY, TASK_QUEUE_PRIORITY_SIZE);
    subscriptionTaskQueue = new SingleConcurrentTaskScheduler(SUBSCRIPTION_TASK_KEY);
    this.destinationType = destinationType;
    subscriptionManager = new DestinationSubscriptionManager(name);
    schemaSubscriptionManager = new DestinationSubscriptionManager(name);
    resource = new ResourceImpl();
    retainManager = new RetainManager(isPersistent(), getPhysicalLocation());

    stats = new DestinationStats(StatsFactory.getDefaultType());

    resourceStatistics = new ResourceStatistics(resource,StatsFactory.getDefaultType());
    destinationJMXBean = new DestinationJMX(this, resourceTaskQueue, subscriptionTaskQueue);
    sharedSubscriptionRegistry = new SharedSubscriptionRegister();
    delayedMessageManager = null;
    delayScheduler = null;
    subscriptionBitsetFactory = DestinationStateManagerFactory.createSubscriptionFactory(this, false, SUBSCRIPTIONS_KEY);
    transactionMessageManager = null;
    closed = false;
    completionQueue = new EventReaperQueue();
    reaperFuture = queueReaper();
  }
  //</editor-fold>

  //<editor-fold desc="Shutdown functions">
  private boolean markClosedAndStopReaper() {
    boolean wasOpen;
    synchronized (reaperLock) {
      wasOpen = !closed;
      closed = true;
      reaperPending = false;
      reaperRetries.clear();
    }
    reaperFuture.cancel(false);
    return wasOpen;
  }

  public void close() throws IOException {
    markClosedAndStopReaper();
    resource.close();
    retainManager.close();
    if (delayedMessageManager != null) {
      delayScheduler.cancel(true);
      delayedMessageManager.close();
    }
    if (transactionMessageManager != null) {
      transactionMessageManager.close();
    }
    if (subscriptionManager != null) {
      subscriptionManager.close();
    }
    if (schemaSubscriptionManager != null) {
      schemaSubscriptionManager.close();
    }
    if(resourceStatistics != null){
      resourceStatistics.close();
    }
  }

  public ResourceProperties getResourceProperties() {
    return resource.getResourceProperties();
  }

  private ScheduledFuture<?> queueReaper() {
    return SimpleTaskScheduler.getInstance().scheduleAtFixedRate(this::requestReaperSafely, 5, 5, TimeUnit.SECONDS);
  }

  private void loadSchema() throws IOException {
    String schemaId = resource.getResourceProperties().getSchemaId();
    SchemaConfig schemaConfig = null;
    if(resource.getResourceProperties().getSchema() != null && !resource.getResourceProperties().getSchema().isEmpty()){
      // Old version lets update
      ConfigurationProperties props = new ConfigurationProperties(resource.getResourceProperties().getSchema());
      if (!props.isEmpty()) {
        ConfigurationProperties config = (ConfigurationProperties) props.get("schema");
        if(config != null){
          schemaId = config.getProperty("uuid");
          schemaConfig = SchemaManager.getInstance().convertAndCreate(getFullyQualifiedNamespace(), config);
          resource.getResourceProperties().setSchemaId(schemaId);
          resource.getResourceProperties().setSchema(null);
          this.updateSchema(schemaConfig, null);
        }
      }
    }
    else{
      schemaConfig = SchemaManager.getInstance().getSchema(schemaId);
    }

    if(schema != null){
      if(schemaConfig == null){
        schemaConfig = SchemaManager.getInstance().getSchema(SchemaManager.DEFAULT_RAW_UUID);
      }
      Schema newSchema = new Schema(schemaConfig);
      schema.update(newSchema);
    }
  }

  public void updateSchema(@NonNull @NotNull SchemaConfig config, @Nullable Message message) throws IOException {
    config = SchemaManager.getInstance().addSchema(getFullyQualifiedNamespace(), config);
    Schema newSchema = new Schema(config);
    ResourceProperties resourceProperties = resource.getResourceProperties();

    if ((schema == null || schema.update(newSchema)) && resourceProperties != null) {
      resourceProperties.setSchemaId(config.getUniqueId());
      resourceProperties.write(new File(fullyQualifiedDirectoryRoot));
      if (message != null && schemaSubscriptionManager.hasSubscriptions()) {
        EngineTask task = new NonDelayedStoreMessageTask(this, schemaSubscriptionManager, message);
        handleTask(task);
      }
    }
  }

  private static String computePath(@NonNull @NotNull DestinationConfigDTO pathManager, UUID uuid) {
    return FilePathHelper.cleanPath(pathManager.getDirectory() + File.separator + uuid.toString() + File.separator);
  }

  //
  // We now need to roll back all events found in the transaction manager
  //
  private void rollbackTransactionsOnReload() throws IOException {
    List<Long> transactionIds = transactionMessageManager.getTransactions();
    for (Long transaction : transactionIds) {
      abort(transaction);
    }
  }

  //
  // Builds a list of message Ids that the server has interest in, any
  // not in the list should be removed from the underlying store
  //
  public void scanForOrphanedMessages() throws IOException{
    if (fullyQualifiedNamespace.startsWith("$SYS")) {
      return;
    }
    synchronized (pendingTransactionalMessages) {
      List<Long> list = new NaturalOrderedLongList(0, new BitSetFactoryImpl(Constants.BITSET_BLOCK_SIZE));
      Long retain = retainManager.current();
      if (retain != null) {
        list.add(retain); // we only have 1 retain event
      }
      list.addAll(subscriptionManager.getAll());
      list.addAll(pendingTransactionalMessages);
      if(list.size() != resource.size()) {
        resource.keepOnly(list);
        Queue<Long> expired = new ArrayDeque<>();
        for(Long subId:list){
          if(!resource.contains(subId)){
            expired.add(subId);
          }
        }
        if (!expired.isEmpty()) {
          expireSubscriptions(expired);
        }
      }
    }
  }

  public List<SubscriptionStateDTO> getSubscriptionStates() {
    List<SubscriptionStateDTO> result = new ArrayList<>();
    result.addAll(subscriptionManager.getSubscriptionStates());
    result.addAll(schemaSubscriptionManager.getSubscriptionStates());
    result.addAll(sharedSubscriptionRegistry.getState());
    return result;
  }

  public void stopSubscriptions() {
    subscriptionTaskQueue.shutdown();
  }

  public void pauseClientRequests() {
    subscriptionManager.pause();
  }

  public void delete() throws IOException {
    ThreadStateContext context = ThreadLocalContext.get();
    Object domain = context == null ? null : context.get("domain");
    if (RESOURCE_TASK_KEY.equals(domain) || SUBSCRIPTION_TASK_KEY.equals(domain)) {
      throw new IOException("Destination deletion cannot drain an engine scheduler from its own task");
    }
    if (markClosedAndStopReaper()) {
      if (resourceStatistics != null) {
        resourceStatistics.close();
      }
      if (delayScheduler != null) {
        delayScheduler.cancel(true);
      }
      drainForDeletion();
      if (transactionMessageManager != null) {
        transactionMessageManager.delete();
      }
      if (subscriptionManager != null ) {
        subscriptionManager.close();
      }
      if (schemaSubscriptionManager != null) {
        schemaSubscriptionManager.close();
      }
      if (delayedMessageManager != null) {
        delayedMessageManager.delete();
      }
      if (retainManager != null) {
        retainManager.close();
      }
      resource.delete();
      if (destinationJMXBean != null) {
        destinationJMXBean.close();
      }
      retireStorageDirectory();
    }
  }

  /** Retire recovery metadata before the namespace can be recreated; physical cleanup is UUID-scoped. */
  private void retireStorageDirectory() throws IOException {
    String location = getPhysicalLocation();
    if (location.isEmpty()) {
      return;
    }
    File directory = new File(location);
    Files.deleteIfExists(new File(directory, ResourceFactory.RESOURCE_FILE_NAME).toPath());
    scheduleDirectoryDeletion(directory, 0);
  }

  private static void scheduleDirectoryDeletion(File directory, int count) {
    try {
      SimpleTaskScheduler.getInstance().schedule(() -> deleteFile(directory, count), 10, TimeUnit.SECONDS);
    } catch (RuntimeException failure) {
      // The destination is retired. Failure to schedule old UUID cleanup must not reserve its namespace.
      logger.log(ServerLogMessages.DESTINATION_MANAGER_DIRECTORY_CLEANUP_FAILED, failure, directory.getAbsolutePath());
    }
  }

  /**
   * Stop delivery on its owning queue, then drain resource work before shutting down the subscription queue.
   * After both queues terminate, the deletion coordinator has exclusive access to the destination's resources.
   */
  private void drainForDeletion() throws IOException {
    try {
      Future<Response> paused = subscriptionTaskQueue.submitAsync(() -> {
        pauseClientRequests();
        if (schemaSubscriptionManager != null) {
          schemaSubscriptionManager.pause();
        }
        return new io.mapsmessaging.engine.tasks.VoidResponse();
      });
      paused.get(10, TimeUnit.SECONDS);
      resourceTaskQueue.shutdown();
      if (!resourceTaskQueue.awaitTermination(10, TimeUnit.SECONDS)) {
        throw new IOException("Timed out draining destination resource tasks");
      }
      stopSubscriptions();
      if (!subscriptionTaskQueue.awaitTermination(10, TimeUnit.SECONDS)) {
        throw new IOException("Timed out draining destination subscription tasks");
      }
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IOException("Interrupted draining destination tasks", interrupted);
    } catch (ExecutionException | TimeoutException | RejectedExecutionException failure) {
      throw new IOException("Unable to drain destination tasks", failure);
    }
  }

  public static void deleteFile(File directoryToBeDeleted, int count) {
    int recursionDepth = count + 1;
    StringBuilder failedFiles = new StringBuilder();
    File[] allContents = directoryToBeDeleted.listFiles();
    if (allContents != null) {
      for (File file : allContents) {
        try {
          if (file.isDirectory() && !Files.isSymbolicLink(file.toPath())) {
            deleteFile(file, recursionDepth);
          }
          else {
            Files.deleteIfExists(file.toPath());
          }
        } catch (IOException e) {
          failedFiles.append(file.getAbsolutePath()).append(",");
        }
      }
    }
    try {
      Files.deleteIfExists(directoryToBeDeleted.toPath());
    } catch (IOException e) {
      failedFiles.append(directoryToBeDeleted.getAbsolutePath()).append(",");
    }
    if (!failedFiles.isEmpty()) {
      if (recursionDepth < 3) {
        scheduleDirectoryDeletion(directoryToBeDeleted, recursionDepth);
      } else {
        logger.log(ServerLogMessages.DESTINATION_MANAGER_DIRECTORY_CLEANUP_FAILED, directoryToBeDeleted.getAbsolutePath());
      }
    }
  }

  //</editor-fold>

  //<editor-fold desc="Get functions to query the destination">

  /**
   * If the underlying resource is file based or memory only based
   *
   * @return True if not using the MemoryResource type
   */
  public boolean isPersistent() {
    return resource.isPersistent();
  }

  /**
   * Returns the resource type for this destination
   *
   * @return ResourceType for this destination
   */
  public DestinationType getResourceType() {
    return destinationType;
  }

  /**
   * All destinations have a physical location within the file system, this can be configured based on the namespace. This returns the root directory for this specific destination
   *
   * @return File path for this destination
   */
  public String getPhysicalLocation() {
    return fullyQualifiedDirectoryRoot;
  }

  /**
   * All destinations have the ability to store a specific message Id as a "retained" message, meaning on new subscriptions this message is delivered first. This function returns
   * the message Id that represents the current "retained" message
   *
   * @return message ID of the retained message, or null if none exists
   */
  public Long getRetainedIdentifier() {
    return retainManager.current();
  }

  /**
   * This function returns the JMX type path so that any child JMX Beans can use to add to it
   *
   * @return This destinations JMX path
   */
  public List<String> getTypePath() {
    if (destinationJMXBean != null) {
      return destinationJMXBean.getTypePath();
    } else {
      return new ArrayList<>();
    }
  }

  /**
   * There are 2 types of messages, ones that are visible to subscribers, normal message flow, and then ones that we have but are not able to release to the clients yet. This could
   * be because they are delayed publishes or they are part of a transaction that has yet to be committed
   *
   * @return the current number of messages that are waiting a state change so they can be delivered to any subscribers
   */
  public long getDelayedMessages() {
    if (delayedMessageManager != null) {
      return delayedMessageManager.size();
    }
    return 0;
  }

  /**
   * There are 2 types of messages, ones that are visible to subscribers, normal message flow, and then ones that we have but are not able to release to the clients yet. This could
   * be because they are delayed publishes or they are part of a transaction that has yet to be committed
   *
   * @return the current number of messages that are waiting a state change so they can be delivered to any subscribers
   */
  public long getPendingTransactions() {
    long pending;
    synchronized (pendingTransactionalMessages) {
      pending = pendingTransactionalMessages.size();
    }
    if (transactionMessageManager != null) {
      pending += transactionMessageManager.size();
    }
    return pending;
  }

  /**
   * Returns the total number of messages currently stored, this includes both types of messages
   *
   * @return number of messages currently at rest in this destination
   * @throws IOException If unable to get the size from the underlying resource implementation
   */
  public long getStoredMessages() throws IOException {
    resource.getStatistics();
    return resource.size();
  }

  //</editor-fold>

  //<editor-fold desc="Subscription management APIs">

  /**
   * Adds a subscription to this destination
   *
   * @param subscription subscription object to be added
   */
  public void addSubscription(@NonNull @NotNull Subscription subscription) {
    stats.subscriptionAdded();
    subscriptionManager.put(subscription.getSessionId(), subscription);
  }

  /**
   * Removes the indicated subscription ID and will delete any messages that are held by this subscription and are not required by any other subscription. Once this is completed
   * messages are, potentially, gone forever.
   *
   * @param subscriptionId Subscription identifier to remove
   * @return the subscription that was removed
   */
  public Subscribable removeSubscription(@NonNull @NotNull String subscriptionId) {
    stats.subscriptionRemoved();
    Subscribable subscription = subscriptionManager.remove(subscriptionId);
    if (subscription != null) {
      Queue<Long> eventQueue = subscription.getAllAtRest();
      // We now need to filter this queue against other subscriptions. If they have interest we MUST NOT remove the event
      // If no other subscriptions have any interest in the event, we must remove it
      if (!eventQueue.isEmpty()) {
        eventQueue = subscriptionManager.scanForInterest(eventQueue);
        if (!eventQueue.isEmpty()) {
          stats.storedMessages(eventQueue.size());
          submit(new BulkRemoveMessageTask(this, eventQueue), PUBLISH_PRIORITY);
        }
      }
    }
    return subscription;
  }
  //</editor-fold>

  /**
   * Invalidate delivery references globally while leaving each subscription's
   * acknowledgement controller available to finish in-flight protocol exchanges.
   */
  public Future<Response> expireSubscriptions(Queue<Long> expired) {
    return submit(new ExpireSubscriptionsTask(subscriptionManager, schemaSubscriptionManager,
        new ArrayDeque<>(expired)));
  }

  public void addSchemaSubscription(@NonNull @NotNull Subscription subscription) {
    stats.subscriptionAdded();
    schemaSubscriptionManager.put(subscription.getSessionId(), subscription);
  }

  public void removeSchemaSubscription(@NonNull @NotNull Subscription subscription) {
    stats.subscriptionRemoved();
    schemaSubscriptionManager.remove(subscription.getSessionId());
  }

  //<editor-fold desc="Message delivery and completion APIs">

  /**
   * Retrieves a message from this destination that matches the unique message Id.
   *
   * @param messageId The message Id of the message to retrieve
   * @return The Message that matches the ID or NULL if no such message is found
   * @throws IOException If, at any point, there are File I/O exceptions when trying to retrieve the message
   */
  public @Nullable Message getMessage(long messageId) throws IOException {
    long nano = System.nanoTime();
    Message message = resource.get(messageId);
    if (message != null) {
      nano = (System.nanoTime() - nano) / 1000;
      getStats().messageReadTime(nano);
      long expiry = message.getExpiry();
      if (expiry > 0 && expiry < System.currentTimeMillis()) {
        submit(new RemoveMessageTask(this, messageId), RETRIEVE_PRIORITY);
        expireSubscriptions(new ArrayDeque<>(List.of(messageId)));
        message = null;
        stats.expiredMessage();
      } else {
        stats.retrievedMessage();
      }
    }
    return message;
  }

  /**
   * Called when the completion task for the message delivery is called, we than scan to see if any other subscriptions require the message, if not, then we simply schedule a
   * removal of the message from the destination
   *
   * @param messageId that the delivery is complete
   */
  /** Release retained ownership through the subscription-domain interest reaper. */
  public void releaseRetainedMessage(long messageId) {
    subscriptionTaskQueue.submit(() -> {
      completionQueue.add(messageId);
      requestReaper();
      return new io.mapsmessaging.engine.tasks.VoidResponse();
    });
  }

  public void complete(long messageId) {
    QueueCleanupTrace.record(fullyQualifiedNamespace, "COMPLETE", messageId, "retained", retainManager.current());
    Long retainedId = retainManager.current();
    if (retainedId == null || retainedId.longValue() != messageId) {
      completionQueue.add(messageId);
      requestReaper();
    }
    stats.deliveredMessage();
  }
  //</editor-fold>

  //<editor-fold desc="Non transactional publishing">

  /**
   * Queue a task to store the supplied message directly to the resource. If the message is indicated to be delivered in the future then a delayed task is run to ensure the correct
   * handling of the event, else it is handled immediately
   *
   * @param message to store
   * @return the number of subscribers that are interested in this message
   * @throws IOException If, at any point, a file I/O exception was raised while storing this message
   */
  @Override
  public int storeMessage(@NonNull @NotNull Message message) throws IOException {
    return handleTask(createStoreMessageTask(message, false));
  }

  /** The future completes after storage and any subscription update, without waiting on the caller. */
  public CompletableFuture<Integer> storeMessageAsync(@NonNull @NotNull Message message) throws IOException {
    Callable<Response> task = createStoreMessageTask(message, true);
    return submitWithCompletion(task, work -> resourceTaskQueue.submitAsync(work, PUBLISH_PRIORITY))
        .thenCompose(DestinationImpl::publicationResult);
  }

  private Callable<Response> createStoreMessageTask(Message message, boolean asynchronous) throws IOException {
    if (isClosed()) {
      throw new IOException("Destination is closed");
    }
    if(message.isBound()){
      throw new IOException("Message is bound to another destination, can not loop events");
    }
    message = applyMessageOverrides(message);
    Callable<Response> task;
    if (message.getDelayed() > 0 && delayedMessageManager != null) {
      task = new DelayedStoreMessageTask(this, message, delayedMessageManager, message.getDelayed());
    } else {
      if (getResourceType().isTopic()) {
        task = new NonDelayedStoreMessageTask(this, subscriptionManager, message, asynchronous);
      } else {
        task = new QueueBasedStoreMessageTask(this, subscriptionManager, message, asynchronous);
      }
    }
    return task;
  }
  //</editor-fold>

  //<editor-fold desc="Single-message transactional publishing APIs">

  /**
   * Stores a message without making it visible to subscribers or changing retained ownership.
   * The resource scheduler allocates the identifier and registers pending ownership before
   * the future completes. The caller must subsequently commit or abort that identifier.
   * Pending ownership is in memory and is not recovered on restart.
   *
   * @param message unbound message to prepare
   * @return future containing the full stored identifier, or an exceptional completion on failure
   * @throws IOException if the message is bound or the destination does not support transactions
   */
  public CompletableFuture<Long> prepareTransactionalMessage(@NonNull @NotNull Message message) throws IOException {
    if (message.isBound()) {
      throw new IOException("Message is bound to another destination, can not loop events");
    }
    if (transactionMessageManager == null) {
      throw new IOException("Destination does not support transactional publishing");
    }
    Message prepared = applyMessageOverrides(message);
    if (prepared.getDelayed() > 0) {
      prepared.setDelayed(prepared.getDelayed() - System.currentTimeMillis());
    }
    return submitWithCompletion(() -> {
      synchronized (pendingTransactionalMessages) {
        if (closed) {
          throw new IOException("Destination is closed");
        }
        storeMessagePayload(prepared);
        long messageId = prepared.getIdentifier();
        pendingTransactionalMessages.add(messageId);
        return new LongResponse(messageId);
      }
    }, work -> resourceTaskQueue.submitAsync(work, PUBLISH_PRIORITY))
        .thenApply(response -> ((LongResponse) response).getResponse());
  }

  /**
   * Transfers a prepared message to retained, delayed or subscriber ownership without storing
   * the payload again. Resource work precedes subscription registration; pending ownership
   * remains in place until registration completes. Concurrent completion requests share the
   * same transition, so a duplicate commit cannot start another publication.
   * Callers must not block an engine scheduler waiting for the returned future.
   *
   * @param messageId identifier returned by preparation on this destination
   * @return future completed after the transition, or exceptionally on failure
   */
  public CompletableFuture<Void> commitTransactionalMessage(long messageId) {
    CompletableFuture<Void> completion;
    synchronized (pendingTransactionalMessages) {
      CompletableFuture<Void> existing = transactionalTransitions.get(messageId);
      if (existing != null) {
        return existing;
      }
      if (!pendingTransactionalMessages.contains(messageId)) {
        return CompletableFuture.completedFuture(null);
      }
      completion = new CompletableFuture<>();
      transactionalTransitions.put(messageId, completion);
    }
    CompletableFuture<Response> resourceCompletion = submitWithCompletion(() -> {
      if (closed) {
        throw new IOException("Destination is closed");
      }
      Message message = resource.get(messageId);
      if (message == null) {
        throw new IOException("Prepared message is missing: " + messageId);
      }
      long expiry = message.getExpiry();
      if (expiry > 0 && expiry < System.currentTimeMillis()) {
        resource.remove(messageId);
        stats.expiredMessage();
        return new LongResponse(0);
      }
      Long previous = message.isRetain() ? retainManager.current() : null;
      updateRetainedMessage(message);
      if (previous != null && !previous.equals(retainManager.current())) {
        releaseRetainedMessage(previous);
      }
      return new FutureResponse(submitSubscriptionAsync(() -> {
        stats.transactionalPublish();
        long delayed = message.getDelayed();
        if (delayed > 0) {
          delayed = System.currentTimeMillis() + delayed;
          message.setDelayed(delayed);
          delayedMessageManager.register(delayed, message);
        } else {
          stats.messagePublished();
          int count = subscriptionManager.register(message);
          if (count == 0) {
            stats.noInterest();
          } else {
            stats.messageSubscribed(count);
          }
        }
        // Release pending ownership on the subscription scheduler, before the reaper
        // can process a completion generated by the newly registered subscriptions.
        synchronized (pendingTransactionalMessages) {
          pendingTransactionalMessages.remove(Long.valueOf(messageId));
        }
        if (delayed <= 0) {
          completionQueue.add(messageId);
          requestReaper();
        }
        return new LongResponse(0);
      }));
    }, work -> resourceTaskQueue.submitAsync(work, PUBLISH_PRIORITY));
    resourceCompletion.thenCompose(response -> {
      if (response instanceof FutureResponse nested && nested.getResponse() instanceof CompletableFuture<?> future) {
        return future.thenApply(ignored -> (Void) null);
      }
      return CompletableFuture.<Void>completedFuture(null);
    }).whenComplete((ignored, failure) -> finishTransactionalTransition(messageId, completion, failure));
    return completion;
  }

  /**
   * Discards an uncommitted message on the resource scheduler. Repeated aborts are harmless;
   * a transition already claimed by commit is allowed to finish without revoking ownership.
   * Callers must abort pending messages on permanent session closure, not on a persistent
   * session's temporary network disconnection.
   *
   * @param messageId identifier returned by preparation on this destination
   * @return future completed after removal, or exceptionally on failure
   */
  public CompletableFuture<Void> abortTransactionalMessage(long messageId) {
    CompletableFuture<Void> completion;
    synchronized (pendingTransactionalMessages) {
      CompletableFuture<Void> existing = transactionalTransitions.get(messageId);
      if (existing != null) {
        return existing;
      }
      if (!pendingTransactionalMessages.contains(messageId)) {
        return CompletableFuture.completedFuture(null);
      }
      completion = new CompletableFuture<>();
      transactionalTransitions.put(messageId, completion);
    }
    submitWithCompletion(() -> {
      if (closed) {
        throw new IOException("Destination is closed");
      }
      resource.remove(messageId);
      return new LongResponse(0);
    }, work -> resourceTaskQueue.submitAsync(work, DELETE_PRIORITY))
        .whenComplete((ignored, failure) -> finishTransactionalTransition(messageId, completion, failure));
    return completion;
  }

  private void finishTransactionalTransition(long messageId, CompletableFuture<Void> completion, Throwable failure) {
    synchronized (pendingTransactionalMessages) {
      if (failure == null) {
        pendingTransactionalMessages.remove(Long.valueOf(messageId));
        transactionalTransitions.remove(messageId);
      }
      // Keep a failed transition claimed: a partially registered publication must not
      // be replayed or removed by a competing request. Recovery requires further handling.
    }
    if (failure == null) {
      completion.complete(null);
    } else {
      completion.completeExceptionally(failure);
    }
  }
  //</editor-fold>

  //<editor-fold desc="Transactional publishing APIs">

  /**
   * Removes ALL messages that this transaction Id references. Typically called if the client disconnected before a commit was called or if another exception was raised during the
   * processing of another part of the transaction
   *
   * @param transactionId This is the internal transaction id that we are to use
   * @throws IOException If the file system raises any File I/O exceptions during the operation
   */
  public void abort(long transactionId) throws IOException {
    submit(new BulkRemoveMessageTask(this, transactionMessageManager.removeBucket(transactionId)), DELETE_PRIORITY);
  }

  /**
   * Commits all messages that are referenced by this transaction id. Basically this function makes the messages visible to any subscribers and can now be delivered.
   *
   * @param transactionId The transaction id to use to release the messages
   * @throws IOException If the file system raises any File I/O exceptions during the operation
   */
  public void commit(long transactionId) throws IOException {
    submit(new TransactionalMessageProcessor(this, subscriptionManager, transactionMessageManager, transactionId));
  }

  /**
   * Adds a new message to the resource and registers the message with the transaction manager using the transaction Id
   *
   * @param transactionId The unique transaction Id to register this message with
   * @param message The message to store but not forward to subscribers yet
   * @throws IOException If the file system raises any File I/O exceptions during the operation
   */
  public void storeTransactionalMessage(long transactionId, @NonNull @NotNull Message message) throws IOException {
    if(message.isBound()){
      throw new IOException("Message is bound to another destination, can not loop events");
    }
    Callable<Response> task;
    if (transactionMessageManager != null) {
      task = new DelayedStoreMessageTask(this, message, transactionMessageManager, transactionId);
    } else {
      task = new NonDelayedStoreMessageTask(this, subscriptionManager, message);
    }
    handleTask(task);
  }

  public Message applyMessageOverrides(@NonNull @NotNull Message message) {
    return MessageOverrides.setOverrides(messageOverrides, message);
  }
  //</editor-fold>

  //<editor-fold desc="Specific shred subscription functions">
  public void addShareRegistry(@NonNull @NotNull SharedSubscriptionManager shareRegistry) {
    sharedSubscriptionRegistry.add(shareRegistry.getName(), shareRegistry);
  }

  public SharedSubscriptionManager findShareRegister(@NonNull @NotNull String sharedName) {
    return sharedSubscriptionRegistry.get(sharedName);
  }

  public void delShareRegistry(@NonNull @NotNull String sharedName) {
    sharedSubscriptionRegistry.del(sharedName);
  }
  //</editor-fold>

  //<editor-fold desc="Pre-delivery functions for messages that we have but can not be distributed to clients yet">
  public DelayedMessageManager getDelayedStatus() {
    return delayedMessageManager;
  }

  public void processDelayedEvents(){
    if (delayedMessageManager != null && !delayedMessageManager.isEmpty()) {
      List<Long> waiting = delayedMessageManager.getBucketIds();
      for (Long expiry : waiting) {
        if (expiry < System.currentTimeMillis()) {
          submit(new DelayedMessageProcessor(this, this.subscriptionManager, delayedMessageManager, expiry));
        } else {
          break;
        }
      }
    }
  }

  public class DelayProcessor implements Runnable {

    @Override
    public void run() {
      processDelayedEvents();
    }
  }
  //</editor-fold>

  //<editor-fold desc="Task Queue functions">

  /**
   * This function will submit a task to deliver events to a subscriber but only if the subscriber are able to receive events and there are messages
   *
   * @param subscription to initiate the scan on
   */
  public void scanForDelivery(@NonNull @NotNull Subscription subscription) {
    MessageDeliveryTask deliveryTask = new MessageDeliveryTask(subscription);
    submit(deliveryTask);
  }

  /**
   * Submits a task to update the subscription structures, this could be an add subscription, remove, ack, rollback etc. Basically anything that updates the state of a
   * subscription
   *
   * @param task to add on the subscription task queue.
   * @return the future response of the task that has been queued
   */
  public Future<Response> submit(@NonNull @NotNull Callable<Response> task) {
    return subscriptionTaskQueue.submit(task);
  }

  /** Completion-aware subscription submission used only by asynchronous publications. */
  public CompletableFuture<Response> submitSubscriptionAsync(@NonNull @NotNull Callable<Response> task) {
    return submitWithCompletion(task, work -> subscriptionTaskQueue.submitAsync(work));
  }

  private static CompletableFuture<Response> submitWithCompletion(Callable<Response> task, Consumer<Callable<Response>> submitter) {
    CompletableFuture<Response> completion = new CompletableFuture<>();
    try {
      submitter.accept(() -> {
        try {
          Response response = task.call();
          completion.complete(response);
          return response;
        } catch (Exception | Error failure) {
          completion.completeExceptionally(failure);
          throw failure;
        }
      });
    } catch (RuntimeException failure) {
      completion.completeExceptionally(failure);
    }
    return completion;
  }

  private static CompletableFuture<Integer> publicationResult(Response response) {
    if (response instanceof FutureResponse nested) {
      if (nested.getResponse() instanceof CompletableFuture<?> completion) {
        return completion.thenApply(DestinationImpl::publishedCount);
      }
      return CompletableFuture.failedFuture(new IOException("Asynchronous publication returned a non-completable subscription response"));
    }
    return CompletableFuture.completedFuture(publishedCount(response));
  }

  private static int publishedCount(Object response) {
    return response instanceof LongResponse count ? (int) count.getResponse() : 0;
  }

  /**
   * Submits a generic task to update the resource of this destination, typically Message addition or deletion are queued here since there is no subscription structure changes they
   * can occur in parallel to the subscription queue
   *
   * @param task to queue on the resource task queue
   * @param priority the priority to process this task, some tasks can be done before other tasks
   * @return the future response of the task that has been queued
   */
  public Future<Response> submit(@NonNull @NotNull Callable<Response> task, int priority) {
    return resourceTaskQueue.submit(task, priority);
  }

  /**
   * Internal helper function that manages the publishing of events into the resource
   *
   * @param task to submit to the task queue
   * @return the number of times the message was delivered to subscribers
   * @throws IOException if, at any point, an exception was raised because of file I/O exceptions
   */
  public int handleTask(@NonNull @NotNull Callable<Response> task) throws IOException {
    Future<Response> future = submit(task, PUBLISH_PRIORITY);
    try {
      Response response = future.get(60, TimeUnit.SECONDS);
      if (response instanceof LongResponse directResponse) {
        return (int) (directResponse).getResponse();
      } else if (response instanceof FutureResponse matchedFutureResponse) {
        response = (matchedFutureResponse).getResponse().get();
        if (response instanceof LongResponse matchedLongResponse) {
          return (int) (matchedLongResponse).getResponse();
        }
      }
      return 0;
    } catch (CancellationException exception) {
      // We have a cancelled task..
      if (!isClosed()) {
        throw exception;
      }
      return 0;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("Thread interrupted");
    } catch (TimeoutException timeout) {
      throw new IOException(timeout.getCause());
    } catch (ExecutionException e) {
      throw new IOException(e.getMessage(), e);
    }
  }
  //</editor-fold>

  //<editor-fold desc="Resource operations">

  /**
   * Physically removes a message from the resource, should not be used directly
   *
   * @param messageId The message id to remove from the resource
   * @throws IOException If any File I/O exceptions raised during the operation
   */
  public void removeMessage(long messageId) throws IOException {
    synchronized (pendingTransactionalMessages) {
      if (pendingTransactionalMessages.contains(messageId)) {
        return;
      }
    }
    long nano = System.nanoTime();
    QueueCleanupTrace.record(fullyQualifiedNamespace, "REMOVE-BEGIN", messageId);
    resource.remove(messageId);
    QueueCleanupTrace.record(fullyQualifiedNamespace, "REMOVE-END", messageId);
    Long retainedId = retainManager.current();
    if (retainedId != null && retainedId.longValue() == messageId) {
      stats.retainedMessages(-1);
      retainManager.replace(null);
    }

    nano = (System.nanoTime() - nano) / 1000; // Make it micro seconds
    getStats().messageDeleteTime(nano);
  }

  /**
   * Adds a message to the resource, should not be used directly
   *
   * @param message The message to add to the resource
   * @throws IOException If any File I/O exceptions raised during the operation
   */
  public void addMessage(Message message) throws IOException {
    storeMessagePayload(message);
    updateRetainedMessage(message);
  }

  private void storeMessagePayload(Message message) throws IOException {
    long nano = System.nanoTime();
    resource.add(message);
    QueueCleanupTrace.record(fullyQualifiedNamespace, "STORED", message.getIdentifier());
    nano = (System.nanoTime() - nano) / 1000;
    getStats().messageWriteTime(nano);
  }

  private void updateRetainedMessage(Message message) throws IOException {
    if (message.isRetain()) {
      if (message.getOpaqueData() == null || message.getOpaqueData().length == 0) {
        retainManager.replace(null);
        stats.retainedMessages(-1);
      } else {
        retainManager.replace(message.getIdentifier());
        stats.retainedMessages(1);
      }
    }
  }

  public DestinationSubscription getSubscription(String subscriptionName) {
    Subscribable subscribable = subscriptionManager.getSubscription(subscriptionName);
    if (subscribable instanceof DestinationSubscription matchedDestinationSubscription) {
      return matchedDestinationSubscription;
    }
    return null;
  }

  //</editor-fold>

  /** Diagnostic snapshot only; subscription/resource observations are not an atomic cross-thread view. */
  public void traceCleanupState(String stage) throws IOException {
    if (QueueCleanupTrace.isEnabled(fullyQualifiedNamespace)) {
      QueueCleanupTrace.record(fullyQualifiedNamespace, stage, -1, "storedIds", resource.getKeys(), "interest", subscriptionManager.getAll());
      synchronized (reaperLock) {
        QueueCleanupTrace.record(fullyQualifiedNamespace, "REAPER-STATE", -1, "queued", reaperQueued, "running", reaperRunning,
            "pending", reaperPending, "completionEmpty", completionQueue.isEmpty(), "retry", reaperRetries.cleanupTraceState());
      }
    }
  }

  /** Guard already queued removals against failures discovered after their interest snapshot. */
  public boolean prepareCompletedRemoval(Queue<Long> messageIds) {
    synchronized (reaperLock) {
      if (closed || reaperRetries.blocksFreshWork()) {
        return false;
      }
      reaperRetries.excludePending(messageIds);
      return true;
    }
  }

  /** Hold an isolated failure until its owning bulk-removal pass releases it for delayed retry. */
  public void holdCompletedMessage(long messageId) {
    synchronized (reaperLock) {
      if (!closed) {
        reaperRetries.hold(messageId);
      }
    }
  }

  /** Preserve failed/unprocessed IDs; the periodic tick retries them after a bounded delay. */
  public void deferCompletedMessages(Queue<Long> messageIds, boolean batchFailure) {
    synchronized (reaperLock) {
      if (closed) {
        return;
      }
      if (QueueCleanupTrace.isEnabled(fullyQualifiedNamespace)) {
        QueueCleanupTrace.record(fullyQualifiedNamespace, "DEFER", -1, "batchFailure", batchFailure, messageIds.toString());
      }
      reaperRetries.defer(messageIds, batchFailure);
    }
  }

  private void requestReaperSafely() {
    try {
      requestReaper();
    } catch (RuntimeException failure) {
      deferCompletedMessages(new ArrayDeque<>(), true);
      logger.log(ServerLogMessages.DESTINATION_REAPER_FAILED, failure, fullyQualifiedNamespace, "periodic submission");
    }
  }

  private void requestReaper() {
    synchronized (reaperLock) {
      if (closed) {
        return;
      }
      if (reaperRetries.blocksFreshWork()) {
        return;
      }
      if (reaperRunning) {
        reaperPending = true;
        return;
      }
      if (reaperQueued || (completionQueue.isEmpty() && !reaperRetries.hasReadyIds())) {
        return;
      }
      reaperQueued = true;
      try {
        subscriptionTaskQueue.submit(new EventReaper());
      } catch (RuntimeException failure) {
        reaperQueued = false;
        reaperRetries.defer(new ArrayDeque<>(), true);
        logger.log(ServerLogMessages.DESTINATION_REAPER_FAILED, failure, fullyQualifiedNamespace, "reaper submission");
        throw failure;
      }
    }
  }

  private final class EventReaper extends EngineTask {

    @Override
    public Response taskCall() {
      synchronized (reaperLock) {
        reaperQueued = false;
        if (closed || reaperRetries.blocksFreshWork()) {
          return new io.mapsmessaging.engine.tasks.VoidResponse();
        }
        reaperRunning = true;
      }
      Queue<Long> completed = new ArrayDeque<>();
      try {
        synchronized (reaperLock) {
          completed = completionQueue.getAndClear();
          reaperRetries.drainReadyInto(completed);
        }
        if (!completed.isEmpty()) {
          Queue<Long> interested = subscriptionManager.getAll();
          if (QueueCleanupTrace.isEnabled(fullyQualifiedNamespace)) {
            QueueCleanupTrace.record(fullyQualifiedNamespace, "REAPER-INTEREST", -1, "candidates", completed.toString(), "interested", interested.toString());
          }
          completed.removeAll(interested);
          synchronized (pendingTransactionalMessages) {
            completed.removeIf(pendingTransactionalMessages::contains);
          }
          if (QueueCleanupTrace.isEnabled(fullyQualifiedNamespace)) {
            QueueCleanupTrace.record(fullyQualifiedNamespace, "REAPER-REMOVE", -1, completed.toString());
          }
          if (!completed.isEmpty()) {
            // Same serial task scheduler, so removal cannot overtake reaper processing.
            subscriptionTaskQueue.submit(new BulkRemoveMessageTask(DestinationImpl.this, completed));
          }
        }
      } catch (RuntimeException processingFailure) {
        deferCompletedMessages(completed, true);
        logger.log(ServerLogMessages.DESTINATION_REAPER_FAILED, processingFailure, fullyQualifiedNamespace, "interest lookup/removal submission");
        try {
          finishReaper();
        } catch (RuntimeException schedulingFailure) {
          processingFailure.addSuppressed(schedulingFailure);
        }
        throw processingFailure;
      }
      finishReaper();
      return new io.mapsmessaging.engine.tasks.VoidResponse();
    }
  }

  private void finishReaper() {
    synchronized (reaperLock) {
      reaperRunning = false;
      boolean rerun = reaperPending || !completionQueue.isEmpty() || reaperRetries.hasReadyIds();
      reaperPending = false;
      if (rerun && !closed && !reaperQueued && !reaperRetries.blocksFreshWork()) {
        reaperQueued = true;
        try {
          subscriptionTaskQueue.submit(new EventReaper());
        } catch (RuntimeException failure) {
          reaperQueued = false;
          reaperRetries.defer(new ArrayDeque<>(), true);
          throw failure;
        }
      }
    }
  }

}

