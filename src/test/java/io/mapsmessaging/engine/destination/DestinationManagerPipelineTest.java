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

import io.mapsmessaging.dto.rest.config.destination.DestinationConfigDTO;
import io.mapsmessaging.engine.tasks.BooleanResponse;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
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
    when(original.submit(any(Callable.class), anyInt())).thenReturn(CompletableFuture.completedFuture(new BooleanResponse(true)));
    pipeline.put(original);

    Assertions.assertSame(original, pipeline.delete(original).get(5, TimeUnit.SECONDS));
    Assertions.assertNull(pipeline.delete(original).get(5, TimeUnit.SECONDS));
    Assertions.assertNull(pipeline.find("/transient/asset").get(5, TimeUnit.SECONDS));
    verify(original, times(1)).submit(any(Callable.class), anyInt());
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
