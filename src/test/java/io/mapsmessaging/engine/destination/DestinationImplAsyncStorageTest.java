/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause
 */

package io.mapsmessaging.engine.destination;

import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.engine.destination.delayed.DelayedMessageManager;
import io.mapsmessaging.engine.destination.subscription.DestinationSubscriptionManager;
import io.mapsmessaging.engine.tasks.Response;
import io.mapsmessaging.utilities.threads.tasks.PriorityTaskScheduler;
import io.mapsmessaging.utilities.threads.tasks.TaskScheduler;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Field;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DestinationImplAsyncStorageTest {

  @Test
  void publicationCompletesOnlyAfterStorageAndSubscriptionUpdate() throws Exception {
    Fixture fixture = new Fixture();
    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);

    assertFalse(completion.isDone());
    verify(fixture.destination, never()).addMessage(any());
    fixture.resourceTask.get().run();
    verify(fixture.destination).addMessage(fixture.message);
    assertFalse(completion.isDone());

    fixture.subscriptionTask.get().run();
    assertEquals(2, completion.join().intValue());
    verify(fixture.subscriptions).register(fixture.message);
    verify(fixture.resources, never()).submit(any(Callable.class), anyInt());
    verify(fixture.subscriptionQueue, never()).submit(any(Callable.class));
  }

  @Test
  void noInterestCompletesWithoutStorageOrSubscriptionUpdate() throws Exception {
    Fixture fixture = new Fixture();
    when(fixture.subscriptions.hasSubscriptions()).thenReturn(false);
    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);
    fixture.resourceTask.get().run();
    assertEquals(0, completion.join().intValue());
    assertNull(fixture.subscriptionTask.get());
    verify(fixture.destination, never()).addMessage(any());
  }

  @Test
  void storageFailureCompletesExceptionallyWithoutSubscriptionUpdate() throws Exception {
    Fixture fixture = new Fixture();
    IOException failure = new IOException("storage failure");
    doThrow(failure).when(fixture.destination).addMessage(fixture.message);

    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);
    fixture.resourceTask.get().run();

    assertSame(failure, assertThrows(CompletionException.class, completion::join).getCause());
    assertNull(fixture.subscriptionTask.get());
  }

  @Test
  void nestedSubscriptionFailureCompletesExceptionally() throws Exception {
    Fixture fixture = new Fixture();
    IllegalStateException failure = new IllegalStateException("subscription failure");
    when(fixture.subscriptions.register(fixture.message)).thenThrow(failure);

    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);
    fixture.resourceTask.get().run();
    assertFalse(completion.isDone());
    fixture.subscriptionTask.get().run();

    assertSame(failure, assertThrows(CompletionException.class, completion::join).getCause());
  }

  @Test
  void resourceSubmissionRejectionCompletesExceptionally() throws Exception {
    Fixture fixture = new Fixture();
    RejectedExecutionException failure = new RejectedExecutionException("closed");
    when(fixture.resources.submitAsync(any(Callable.class), eq(DestinationImpl.PUBLISH_PRIORITY))).thenThrow(failure);
    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);
    assertSame(failure, assertThrows(CompletionException.class, completion::join).getCause());
  }

  @Test
  void delayedStoragePreservesDelayAndCompletesDirectly() throws Exception {
    Fixture fixture = new Fixture();
    DelayedMessageManager delayed = mock(DelayedMessageManager.class);
    fixture.set("delayedMessageManager", delayed);
    when(fixture.message.getDelayed()).thenReturn(5000L);
    CompletableFuture<Integer> completion = fixture.destination.storeMessageAsync(fixture.message);

    fixture.resourceTask.get().run();
    assertEquals(1, completion.join().intValue());
    verify(delayed).register(5000L, fixture.message);
    assertNull(fixture.subscriptionTask.get());
  }

  @SuppressWarnings({"rawtypes", "unchecked"})
  private static final class Fixture {
    private final DestinationImpl destination = mock(DestinationImpl.class, CALLS_REAL_METHODS);
    private final PriorityTaskScheduler resources = mock(PriorityTaskScheduler.class);
    private final TaskScheduler subscriptionQueue = mock(TaskScheduler.class);
    private final DestinationSubscriptionManager subscriptions = mock(DestinationSubscriptionManager.class);
    private final Message message = mock(Message.class);
    private final AtomicReference<FutureTask<Response>> resourceTask = new AtomicReference<>();
    private final AtomicReference<FutureTask<Response>> subscriptionTask = new AtomicReference<>();

    private Fixture() throws Exception {
      set("resourceTaskQueue", resources);
      set("subscriptionTaskQueue", subscriptionQueue);
      set("subscriptionManager", subscriptions);
      set("destinationType", DestinationType.TOPIC);
      set("stats", mock(DestinationStats.class));
      set("messageOverrides", null);
      doNothing().when(destination).addMessage(any());
      when(subscriptions.hasSubscriptions()).thenReturn(true);
      when(subscriptions.register(message)).thenReturn(2);
      when(resources.submitAsync(any(Callable.class), eq(DestinationImpl.PUBLISH_PRIORITY))).thenAnswer(invocation -> {
        FutureTask<Response> task = new FutureTask<>(invocation.getArgument(0));
        resourceTask.set(task);
        return task;
      });
      when(subscriptionQueue.submitAsync(any(Callable.class))).thenAnswer(invocation -> {
        FutureTask<Response> task = new FutureTask<>(invocation.getArgument(0));
        subscriptionTask.set(task);
        return task;
      });
    }

    private void set(String name, Object value) throws Exception {
      Field field = DestinationImpl.class.getDeclaredField(name);
      field.setAccessible(true);
      field.set(destination, value);
    }
  }
}
