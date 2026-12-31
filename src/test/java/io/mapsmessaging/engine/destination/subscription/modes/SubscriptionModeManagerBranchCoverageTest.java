package io.mapsmessaging.engine.destination.subscription.modes;

import io.mapsmessaging.api.features.DestinationMode;
import io.mapsmessaging.dto.rest.session.SubscriptionStateDTO;
import io.mapsmessaging.engine.destination.DestinationImpl;
import io.mapsmessaging.engine.destination.subscription.Subscription;
import io.mapsmessaging.engine.destination.subscription.SubscriptionContext;
import io.mapsmessaging.engine.destination.subscription.SubscriptionController;
import io.mapsmessaging.engine.destination.subscription.set.DestinationSet;
import io.mapsmessaging.engine.destination.subscription.tasks.UnsubscribeTask;
import io.mapsmessaging.engine.tasks.Response;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.HashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SubscriptionModeManagerBranchCoverageTest {

  @Test
  void addGetRemoveAndDetailsOperateOnActiveSubscriptions() {
    TestManager manager = new TestManager();
    DestinationImpl destination = mock(DestinationImpl.class);
    Subscription subscription = mock(Subscription.class);
    SubscriptionStateDTO state = new SubscriptionStateDTO();
    when(subscription.getState()).thenReturn(state);

    manager.add(subscription, destination);

    assertSame(subscription, manager.get(destination));
    assertEquals(java.util.List.of(state), manager.getDetails());
    assertSame(subscription, manager.remove(destination));
    assertNull(manager.get(destination));
  }

  @Test
  void closeAndShutdownSelectDeleteVersusCloseBehavior() throws Exception {
    TestManager manager = new TestManager();
    DestinationImpl one = mock(DestinationImpl.class);
    Subscription first = mock(Subscription.class);
    manager.add(first, one);

    manager.close(false);
    verify(first).delete();

    DestinationImpl two = mock(DestinationImpl.class);
    Subscription second = mock(Subscription.class);
    manager.add(second, two);

    manager.shutdown();
    verify(second).close();
    assertTrue(manager.getDetails().isEmpty());
  }

  @Test
  void hibernateAndHibernateSubscriptionReachMatchingSubscriptions() {
    TestManager manager = new TestManager();
    DestinationImpl matching = mock(DestinationImpl.class);
    DestinationImpl other = mock(DestinationImpl.class);
    when(matching.getFullyQualifiedNamespace()).thenReturn("/match");
    when(other.getFullyQualifiedNamespace()).thenReturn("/other");
    Subscription first = mock(Subscription.class);
    Subscription second = mock(Subscription.class);
    manager.add(first, matching);
    manager.add(second, other);

    manager.hibernateSubscription("/match");
    verify(first).hibernate();
    verify(second, never()).hibernate();

    manager.hibernate();
    verify(first, times(2)).hibernate();
    verify(second).hibernate();
  }

  @Test
  void concurrentDestinationMutationsPreserveEverySubscription() throws Exception {
    TestManager manager = new TestManager();
    int workers = 8;
    int count = 64;
    List<DestinationImpl> destinations = new ArrayList<>();
    List<Subscription> subscriptions = new ArrayList<>();
    for (int i = 0; i < workers * count; i++) {
      destinations.add(mock(DestinationImpl.class));
      subscriptions.add(mock(Subscription.class));
    }
    try (java.util.concurrent.ExecutorService executor = Executors.newFixedThreadPool(workers)) {
      for (int round = 0; round < 20; round++) {
        CountDownLatch start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        for (int worker = 0; worker < workers; worker++) {
          int offset = worker * count;
          tasks.add(executor.submit(() -> {
            start.await();
            for (int i = offset; i < offset + count; i++) {
              manager.add(subscriptions.get(i), destinations.get(i));
              assertSame(subscriptions.get(i), manager.get(destinations.get(i)));
            }
            return null;
          }));
        }
        start.countDown();
        for (Future<?> task : tasks) {
          task.get(10, TimeUnit.SECONDS);
        }
        assertEquals(workers * count, manager.getDetails().size());
        tasks.clear();
        CountDownLatch removeStart = new CountDownLatch(1);
        for (int worker = 0; worker < workers; worker++) {
          int offset = worker * count;
          tasks.add(executor.submit(() -> {
            removeStart.await();
            for (int i = offset; i < offset + count; i++) {
              assertSame(subscriptions.get(i), manager.remove(destinations.get(i)));
            }
            return null;
          }));
        }
        removeStart.countDown();
        for (Future<?> task : tasks) {
          task.get(10, TimeUnit.SECONDS);
        }
        assertTrue(manager.getDetails().isEmpty());
      }
    }
  }

  @Test
  void lifecycleDeletionPreservesExactSubscriptionWhileAdministrativeDeletionRemovesIt() {
    TestManager manager = new TestManager();
    String topic = "/transient/asset";
    DestinationImpl original = mock(DestinationImpl.class);
    DestinationImpl replacement = mock(DestinationImpl.class);
    when(original.getFullyQualifiedNamespace()).thenReturn(topic);
    when(replacement.getFullyQualifiedNamespace()).thenReturn(topic);
    SubscriptionContext context = new SubscriptionContext(topic);
    DestinationSet set = new DestinationSet(context, Map.of(topic, original));
    Map<String, DestinationSet> subscriptions = new HashMap<>();
    subscriptions.put(context.getKey(), set);
    manager.add(mock(Subscription.class), original);

    manager.deleted(original, subscriptions, true);
    assertSame(set, subscriptions.get(context.getKey()));
    assertTrue(set.isEmpty());
    assertNull(manager.get(original));

    assertTrue(set.add(replacement));
    manager.add(mock(Subscription.class), replacement);
    manager.deleted(replacement, subscriptions);
    assertTrue(subscriptions.isEmpty());
    assertNull(manager.get(replacement));
  }

  @Test
  void closeDoesNotHoldIndexLockWhileDeletingSubscription() throws Exception {
    TestManager manager = new TestManager();
    DestinationImpl firstDestination = mock(DestinationImpl.class);
    DestinationImpl secondDestination = mock(DestinationImpl.class);
    Subscription first = mock(Subscription.class);
    Subscription second = mock(Subscription.class);
    manager.add(first, firstDestination);
    try (java.util.concurrent.ExecutorService executor = Executors.newSingleThreadExecutor()) {
      doAnswer(invocation -> {
        Future<?> task = executor.submit(() -> manager.add(second, secondDestination));
        task.get(5, TimeUnit.SECONDS);
        return null;
      }).when(first).delete();
      manager.close(false);
      assertNull(manager.get(firstDestination));
      assertSame(second, manager.get(secondDestination));
    }
  }

  private static final class TestManager extends SubscriptionModeManager {
    TestManager() {
      super(DestinationMode.NORMAL);
    }

    @Override
    protected String adjustUnsubscribeId(String id) {
      return id;
    }

    @Override
    protected UnsubscribeTask createUnsubscribeTask(
        SubscriptionController controller,
        DestinationImpl destination,
        DestinationSet destinationSet,
        AtomicLong counter) {
      return null;
    }

    @Override
    protected Future<Response> scheduleSubscription(
        SubscriptionController controller,
        SubscriptionContext context,
        DestinationImpl destinationImpl,
        AtomicLong counter) {
      return null;
    }
  }
}