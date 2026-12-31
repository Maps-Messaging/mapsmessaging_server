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

import io.mapsmessaging.api.features.DestinationType;
import io.mapsmessaging.dto.rest.config.destination.DestinationConfigDTO;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.io.IOException;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;

import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class DestinationManagerPipelineTest {

  @Test
  void staleDeletionCannotRemoveReplacement() throws Exception {
    DestinationManagerPipeline pipeline = new DestinationManagerPipeline(mock(DestinationConfigDTO.class), Map.of(), new DestinationUpdateManager());
    DestinationImpl original = mock(DestinationImpl.class);
    DestinationImpl replacement = mock(DestinationImpl.class);
    when(original.getFullyQualifiedNamespace()).thenReturn("/transient/asset");
    when(replacement.getFullyQualifiedNamespace()).thenReturn("/transient/asset");
    pipeline.put(original);
    pipeline.put(replacement);

    Assertions.assertNull(pipeline.delete(original).get(5, TimeUnit.SECONDS));
    Assertions.assertSame(replacement, pipeline.find("/transient/asset").get(5, TimeUnit.SECONDS));
    verify(original, never()).submit(any(Callable.class), anyInt());
    verify(replacement, never()).submit(any(Callable.class), anyInt());
  }

  @Test
  void repeatedDeletionOfAbsentDestinationIsHarmless() throws Exception {
    DestinationManagerPipeline pipeline = new DestinationManagerPipeline(mock(DestinationConfigDTO.class), Map.of(), new DestinationUpdateManager());
    DestinationImpl original = mock(DestinationImpl.class);
    when(original.getFullyQualifiedNamespace()).thenReturn("/transient/asset");
    pipeline.put(original);

    Assertions.assertSame(original, pipeline.delete(original).get(5, TimeUnit.SECONDS));
    Assertions.assertNull(pipeline.delete(original).get(5, TimeUnit.SECONDS));
    Assertions.assertNull(pipeline.find("/transient/asset").get(5, TimeUnit.SECONDS));
    verify(original, times(1)).delete();
  }


  @Test
  void deletionWaitsWithoutBlockingOtherNamesOnTheStripe() throws Exception {
    DestinationUpdateManager listeners = new DestinationUpdateManager();
    DestinationManagerListener listener = mock(DestinationManagerListener.class);
    listeners.add(listener);
    DestinationManagerPipeline pipeline = new DestinationManagerPipeline(mock(DestinationConfigDTO.class), Map.of(), listeners);
    DestinationImpl original = mock(DestinationImpl.class);
    DestinationImpl unrelated = mock(DestinationImpl.class);
    when(original.getFullyQualifiedNamespace()).thenReturn("/transient/asset");
    when(unrelated.getFullyQualifiedNamespace()).thenReturn("/other");
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    doAnswer(invocation -> {
      entered.countDown();
      Assertions.assertTrue(release.await(5, TimeUnit.SECONDS));
      return null;
    }).when(original).delete();
    pipeline.put(original);
    pipeline.put(unrelated);
    CompletableFuture<DestinationImpl> deleted = pipeline.delete(original);
    try {
      Assertions.assertTrue(entered.await(5, TimeUnit.SECONDS));
      CompletableFuture<DestinationImpl> duplicate = pipeline.delete(original);
      CompletableFuture<DestinationImpl> lookup = pipeline.find("/transient/asset");
      Assertions.assertSame(unrelated, pipeline.find("/other").get(5, TimeUnit.SECONDS));
      Assertions.assertFalse(deleted.isDone());
      Assertions.assertFalse(duplicate.isDone());
      Assertions.assertFalse(lookup.isDone());
      release.countDown();
      Assertions.assertSame(original, deleted.get(5, TimeUnit.SECONDS));
      Assertions.assertSame(original, duplicate.get(5, TimeUnit.SECONDS));
      Assertions.assertNull(lookup.get(5, TimeUnit.SECONDS));
      verify(original, times(1)).delete();
      verify(listener, times(1)).deleted(original);
    } finally {
      release.countDown();
    }
  }

  @Test
  void failedLogicalTeardownDoesNotReportSuccessOrExposePartiallyDeletedNamespace() throws Exception {
    DestinationUpdateManager listeners = new DestinationUpdateManager();
    DestinationManagerListener listener = mock(DestinationManagerListener.class);
    listeners.add(listener);
    DestinationManagerPipeline pipeline = new DestinationManagerPipeline(mock(DestinationConfigDTO.class), Map.of(), listeners);
    DestinationImpl original = mock(DestinationImpl.class);
    when(original.getFullyQualifiedNamespace()).thenReturn("/transient/asset");
    IOException failure = new IOException("logical teardown failed");
    doThrow(failure).when(original).delete();
    pipeline.put(original);

    Assertions.assertSame(failure, Assertions.assertThrows(ExecutionException.class,
        () -> pipeline.delete(original).get(5, TimeUnit.SECONDS)).getCause());
    Assertions.assertThrows(ExecutionException.class, () -> pipeline.find("/transient/asset").get(5, TimeUnit.SECONDS));
    Assertions.assertThrows(ExecutionException.class, () -> pipeline.create("/transient/asset", DestinationType.TOPIC).get(5, TimeUnit.SECONDS));
    verify(listener, never()).deleted(original);
  }

  @Test
  void matchesNamespace_requiresTopicLevelBoundary() {
    Assertions.assertTrue(DestinationManagerPipeline.matchesNamespace("/fleet/drone", "/fleet/drone"));
    Assertions.assertTrue(DestinationManagerPipeline.matchesNamespace("/fleet/drone/status", "/fleet/drone"));
    Assertions.assertTrue(DestinationManagerPipeline.matchesNamespace("/fleet/drone/status", "/fleet/drone/"));
    Assertions.assertTrue(DestinationManagerPipeline.matchesNamespace("anything", "/"));
    Assertions.assertFalse(DestinationManagerPipeline.matchesNamespace("/fleet/droneBackup", "/fleet/drone"));
    Assertions.assertFalse(DestinationManagerPipeline.matchesNamespace("/other/drone", "/fleet/drone"));
  }
}
