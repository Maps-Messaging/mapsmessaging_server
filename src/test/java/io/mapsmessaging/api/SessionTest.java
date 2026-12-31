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

import io.mapsmessaging.api.features.ClientAcknowledgement;
import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.features.QualityOfService;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.engine.destination.subscription.SubscriptionContext;
import io.mapsmessaging.engine.destination.subscription.SubscriptionController;
import io.mapsmessaging.engine.resources.ResourceFactory;
import io.mapsmessaging.engine.session.FakeProtocol;
import io.mapsmessaging.engine.session.ProtocolMessageListener;
import io.mapsmessaging.engine.session.SessionManagerTest;
import io.mapsmessaging.network.ProtocolClientConnection;
import io.mapsmessaging.test.WaitForState;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import lombok.NonNull;
import org.jetbrains.annotations.NotNull;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInfo;

class SessionTest extends MessageAPITest implements ProtocolMessageListener {


  private final AtomicInteger receivedKeepAlive  = new AtomicInteger(0);
  private final Queue<MessageDetails> messageList = new ConcurrentLinkedQueue<>();


  @Test
  @DisplayName("Simple session construction tests")
  void sessionConstructionTest(TestInfo testInfo) throws Exception {
    int initialCount = SessionManagerTest.getInstance().nonCanSessionCount();
    String sessionName = testInfo.getTestMethod().get().getName();
    Session session = createSession(sessionName, 5, 2, false, this);
    Assertions.assertTrue(SessionManagerTest.getInstance().hasSessions());
    Destination destinationImpl = session.findDestination("topic1", DestinationType.TOPIC).get();
    Assertions.assertNotNull(destinationImpl);
    SubscriptionContextBuilder subContextBuilder = new SubscriptionContextBuilder("topic1", ClientAcknowledgement.AUTO);
    SubscribedEventManager subscription = session.addSubscription(subContextBuilder.build());
    Assertions.assertNotNull(subscription);
    //
    // Send a message
    //
    MessageBuilder messageBuilder = new MessageBuilder();
    messageBuilder.setOpaqueData("Hi There".getBytes());
    destinationImpl.storeMessage(messageBuilder.build());
    synchronized (messageList) {
      int counter = 0;
      while (messageList.isEmpty() && counter < 5) {
        counter++;
        messageList.wait(100);
      }
    }
    Assertions.assertFalse(messageList.isEmpty());

    close(session);
    Assertions.assertFalse(SessionManagerTest.getInstance().hasActiveSession(sessionName));
    Assertions.assertEquals(initialCount, SessionManagerTest.getInstance().nonCanSessionCount());
    TimeUnit.SECONDS.sleep(4);
    if(SessionManagerTest.getInstance().hasIdleSessions()){
      for(String idleSessionName:SessionManagerTest.getInstance().getIdleSessions()){
        if (SessionManagerTest.getInstance().isCanBackedSession(idleSessionName)) {
          continue;
        }
        SubscriptionController controller = SessionManagerTest.getInstance().getIdleSubscriptions(idleSessionName);
        if (controller != null) {
          System.err.println("Left over controller::"+controller.getSessionId()+" Timeout::"+controller.getTimeout());
          super.closeSession(controller.getSessionId());
        }
      }
    }
    Assertions.assertEquals(initialCount, SessionManagerTest.getInstance().nonCanSessionCount());
  }

  @Test
  @DisplayName("Simple session close on duplication tests")
  void sessionCloseOnDuplicateTest(TestInfo testInfo) throws Exception {
    Session session1 = createSession(testInfo.getTestMethod().get().getName(), 5, 2, false, this);
    Assertions.assertTrue(hasSessions());
    Assertions.assertFalse(session1.isClosed());

    Session session2 = createSession(testInfo.getTestMethod().get().getName(), 5, 2, false, this);
    Assertions.assertTrue(hasSessions());
    Assertions.assertTrue(session1.isClosed());
    Assertions.assertFalse(session2.isClosed());
  }

  @Test
  @DisplayName("Simple session expiry tests")
  void sessionExpiryTest(TestInfo testInfo) throws Exception {
    int initialCount = SessionManagerTest.getInstance().sessionCount();

    Session session = createSession(testInfo.getTestMethod().get().getName(), 5, 2, true, this, true);
    close(session);
    session = createSession(testInfo.getTestMethod().get().getName(), 5, 2, true, this);
    Assertions.assertTrue(hasSessions());

    SubscriptionContextBuilder subContectBuilder = new SubscriptionContextBuilder("topic1", ClientAcknowledgement.AUTO);
    SubscribedEventManager subscription = session.addSubscription(subContectBuilder.build());
    Assertions.assertNotNull(subscription);

    close(session);
    Assertions.assertEquals(initialCount, SessionManagerTest.getInstance().sessionCount());

    int size = SessionManagerTest.getInstance().getIdleSessions().size();
    Assertions.assertTrue(size>0);
    SubscriptionController subscriptionController = SessionManagerTest.getInstance().getIdleSubscriptions(testInfo.getTestMethod().get().getName());
    Assertions.assertNotNull(subscriptionController);
    Map<String, SubscriptionContext> map = subscriptionController.getSubscriptions();
    Assertions.assertEquals(1, map.size());
    SubscriptionContext context = map.get("$normaltopic1");
    Assertions.assertNotNull(context);
    TimeUnit.SECONDS.sleep(3);
    Assertions.assertTrue(SessionManagerTest.getInstance().getIdleSessions().size() < size);
  }

  @Test
  @DisplayName("Simple session keep alive state")
  void sessionKeepAlive(TestInfo testInfo) throws Exception {
    String sessionName = testInfo.getTestMethod().get().getName();
    receivedKeepAlive.set(0);
    FakeProtocol fakeProtocol = new FakeProtocol(this) {
      @Override
      public long getKeepAliveTaskInterval() {
        return 500;
      }
    };
    SessionContextBuilder sessionContextBuilder = new SessionContextBuilder(sessionName, new ProtocolClientConnection(fakeProtocol));
    sessionContextBuilder.setPersistentSession(true)
        .setResetState(true)
        .setReceiveMaximum(100)
        .setSessionExpiry(2);
    Session session = createSession(sessionContextBuilder, this);

    try {
      Assertions.assertTrue(SessionManagerTest.getInstance().hasActiveSession(sessionName));
      WaitForState.waitFor(2, TimeUnit.SECONDS, () -> receivedKeepAlive.get() != 0);
      Assertions.assertTrue(receivedKeepAlive.get() != 0);

      close(session);
      Assertions.assertTrue(session.isClosed());
      Assertions.assertFalse(SessionManagerTest.getInstance().hasActiveSession(sessionName));
      Assertions.assertNotNull(SessionManagerTest.getInstance().getIdleSubscriptions(sessionName));

      int keepAliveCountAtClose = receivedKeepAlive.get();
      WaitForState.waitFor(3, TimeUnit.SECONDS,
          () -> receivedKeepAlive.get() != keepAliveCountAtClose || SessionManagerTest.getInstance().getIdleSubscriptions(sessionName) == null);

      Assertions.assertEquals(keepAliveCountAtClose, receivedKeepAlive.get());
      Assertions.assertNull(SessionManagerTest.getInstance().getIdleSubscriptions(sessionName));
    } finally {
      if (!session.isClosed()) {
        close(session);
      }
      if (SessionManagerTest.getInstance().getIdleSubscriptions(sessionName) != null) {
        SessionManagerTest.getInstance().closeIdleSession(sessionName);
      }
    }
  }

  @Test
  void lifecycleDeletionReleasesPublisherAndSubscriberCachesAndRecreatesSubscriptions() throws Exception {
    String topic = "/transient-test/" + UUID.randomUUID();
    Session publisher = createSession("lifecycle-publisher-" + UUID.randomUUID(), 5, 2, false, this);
    Session subscriber = createSession("lifecycle-subscriber-" + UUID.randomUUID(), 5, 2, false, this);
    Destination replacement = null;
    try {
      Destination original = publisher.findDestination(topic, DestinationType.TOPIC).get(5, TimeUnit.SECONDS);
      Destination subscriberHandle = subscriber.findDestination(topic, DestinationType.TOPIC).get(5, TimeUnit.SECONDS);
      subscriber.addSubscription(new SubscriptionContextBuilder(topic, ClientAcknowledgement.AUTO).build());
      Assertions.assertSame(original.destinationImpl, subscriberHandle.destinationImpl);
      String namespace = original.getFullyQualifiedNamespace();
      Path oldDirectory = Path.of(original.destinationImpl.getPhysicalLocation());
      Assertions.assertTrue(Files.exists(oldDirectory.resolve(ResourceFactory.RESOURCE_FILE_NAME)));
      Assertions.assertTrue(publisher.destinations.containsKey(namespace));
      Assertions.assertTrue(subscriber.destinations.containsKey(namespace));

      publisher.deleteForLifecycle(original).get(30, TimeUnit.SECONDS);
      Assertions.assertTrue(original.isClosed());
      Assertions.assertNull(ResourceFactory.getInstance().scanForProperties(oldDirectory.toFile()));
      Assertions.assertFalse(publisher.destinations.containsKey(namespace));
      Assertions.assertFalse(subscriber.destinations.containsKey(namespace));

      replacement = publisher.findDestination(topic, DestinationType.TOPIC).get(5, TimeUnit.SECONDS);
      Assertions.assertNotSame(original.destinationImpl, replacement.destinationImpl);
      Path replacementDirectory = Path.of(replacement.destinationImpl.getPhysicalLocation());
      Assertions.assertNotEquals(oldDirectory, replacementDirectory);
      Assertions.assertNotNull(ResourceFactory.getInstance().scanForProperties(replacementDirectory.toFile()));
      publisher.deleteForLifecycle(original).get(5, TimeUnit.SECONDS);
      Assertions.assertTrue(Files.exists(replacementDirectory.resolve(ResourceFactory.RESOURCE_FILE_NAME)));
      Assertions.assertFalse(replacement.isClosed());
      messageList.clear();
      replacement.storeMessage(new MessageBuilder().setOpaqueData(new byte[]{42}).build());
      WaitForState.waitFor(5, TimeUnit.SECONDS, () -> !messageList.isEmpty());
      Assertions.assertFalse(messageList.isEmpty(), "Exact subscriber must resume on the recreated topic");
    } finally {
      if (replacement != null) {
        publisher.deleteDestination(replacement).get(30, TimeUnit.SECONDS);
      }
      close(subscriber);
      close(publisher);
    }
  }

  @Test
  @DisplayName("Simple session subscriptions")
  void idleSessionSubscriptions(TestInfo testInfo) throws Exception {
    int initialCount = SessionManagerTest.getInstance().sessionCount();

    receivedKeepAlive.set(0);
    Session session = createSession(testInfo.getTestMethod().get().getName(), 5, 10000, true, this);
    session.resumeState();

    Destination destination = session.findDestination("topic1", DestinationType.TOPIC).get();
    Assertions.assertNotNull(destination);
    session.deleteDestination(destination).get(30, TimeUnit.SECONDS);

    destination = session.findDestination("topic1", DestinationType.TOPIC).get();
    Assertions.assertNotNull(destination);

    SubscriptionContextBuilder subContextBuilder = new SubscriptionContextBuilder("topic1", ClientAcknowledgement.AUTO);
    SubscribedEventManager subscription = session.addSubscription(subContextBuilder.build());
    Assertions.assertNotNull(subscription);

    Assertions.assertTrue(hasSessions());

    MessageBuilder messageBuilder = new MessageBuilder();
    messageBuilder.setOpaqueData("Hi There".getBytes());
    messageBuilder.storeOffline(true);
    messageBuilder.setQoS(QualityOfService.AT_MOST_ONCE);
    destination.storeMessage(messageBuilder.build());

    int count = 0;
    while(messageList.isEmpty() && count < 100){
      delay(1);
      count++;
    }
    Assertions.assertFalse(messageList.isEmpty());
    messageList.clear();
    close(session);

    messageBuilder = new MessageBuilder();
    messageBuilder.setOpaqueData("Hi There".getBytes());
    messageBuilder.storeOffline(true);
    messageBuilder.storeOffline(true);
    messageBuilder.setQoS(QualityOfService.AT_MOST_ONCE);
    destination.storeMessage(messageBuilder.build());
    count = 0;
    while(messageList.isEmpty() && count < 100){
      delay(1);
      count++;
    }
    Assertions.assertTrue(messageList.isEmpty());

    session = createSession(testInfo.getTestMethod().get().getName(), 5, 1, true, this);
    session.resumeState();
    count = 0;
    while(messageList.isEmpty() && count < 100){
      delay(1);
      count++;
    }
    Assertions.assertFalse(messageList.isEmpty());

    close(session);
    Assertions.assertEquals(initialCount, SessionManagerTest.getInstance().sessionCount());
    Assertions.assertTrue(SessionManagerTest.getInstance().hasIdleSessions());
    count = 0;
    while(SessionManagerTest.getInstance().hasIdleSessions() && count < 110){
      delay(100);
      count++;
    }
    Assertions.assertFalse(SessionManagerTest.getInstance().hasIdleSessions());
  }

  @Override
  public void sendMessage(@NotNull @NonNull MessageEvent messageEvent) {
    MessageDetails md = new MessageDetails(messageEvent.getSubscription(), messageEvent.getMessage());
    messageList.add(md);
    messageEvent.getCompletionTask().run();
  }

  @Override
  public void sendKeepAlive() {
    receivedKeepAlive.incrementAndGet();
  }

  private final static class MessageDetails{
    Message message;
    SubscribedEventManager subscription;

    public MessageDetails(SubscribedEventManager subscription, Message message) {
      this.message = message;
      this.subscription = subscription;
    }

  }
}
