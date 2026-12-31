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
import io.mapsmessaging.engine.destination.DestinationImpl;
import io.mapsmessaging.engine.session.MessageCallback;
import io.mapsmessaging.engine.session.SessionImpl;
import io.mapsmessaging.engine.session.security.SecurityContext;
import java.io.IOException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SessionDestinationDeletionTest {

  @Test
  void failedDeletionCompletesExceptionallyWithoutEvictingOpenHandle() throws Exception {
    SessionImpl engine = mock(SessionImpl.class);
    when(engine.getSecurityContext()).thenReturn(mock(SecurityContext.class));
    DestinationImpl original = destination();
    when(engine.findDestination("/transient", DestinationType.TOPIC, null)).thenReturn(CompletableFuture.completedFuture(original));
    Session session = new Session(engine, mock(MessageListener.class));
    Destination handle = session.findDestination("/transient", DestinationType.TOPIC).get(5, TimeUnit.SECONDS);

    IOException failure = new IOException("Deletion failed");
    when(engine.deleteDestination(original)).thenReturn(CompletableFuture.failedFuture(failure));
    assertSame(failure, assertThrows(ExecutionException.class, () -> session.deleteDestination(handle).get(5, TimeUnit.SECONDS)).getCause());
    assertSame(handle, session.destinations.get("/transient"));
  }

  @Test
  void oldDeletionNotificationCannotEvictReplacementHandle() throws Exception {
    SessionImpl engine = mock(SessionImpl.class);
    when(engine.getSecurityContext()).thenReturn(mock(SecurityContext.class));
    DestinationImpl original = destination();
    DestinationImpl replacement = destination();
    when(engine.findDestination("/transient", DestinationType.TOPIC, null))
        .thenReturn(CompletableFuture.completedFuture(original), CompletableFuture.completedFuture(replacement));
    Session session = new Session(engine, mock(MessageListener.class));
    ArgumentCaptor<MessageCallback> callback = ArgumentCaptor.forClass(MessageCallback.class);
    verify(engine).setMessageCallback(callback.capture());
    Destination oldHandle = session.findDestination("/transient", DestinationType.TOPIC).get(5, TimeUnit.SECONDS);
    when(original.isClosed()).thenReturn(true);
    callback.getValue().destinationDeleted(original);
    assertTrue(oldHandle.isClosed());
    assertFalse(session.destinations.containsKey("/transient"));

    Destination newHandle = session.findDestination("/transient", DestinationType.TOPIC).get(5, TimeUnit.SECONDS);
    callback.getValue().destinationDeleted(original);
    assertSame(replacement, newHandle.destinationImpl);
    assertSame(newHandle, session.destinations.get("/transient"));
  }

  private static DestinationImpl destination() {
    DestinationImpl destination = mock(DestinationImpl.class);
    when(destination.getFullyQualifiedNamespace()).thenReturn("/transient");
    when(destination.getResourceType()).thenReturn(DestinationType.TOPIC);
    return destination;
  }
}
