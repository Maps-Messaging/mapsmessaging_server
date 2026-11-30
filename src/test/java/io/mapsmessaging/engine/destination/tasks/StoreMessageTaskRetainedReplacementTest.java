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

package io.mapsmessaging.engine.destination.tasks;

import io.mapsmessaging.api.message.Message;
import io.mapsmessaging.engine.destination.DestinationImpl;
import io.mapsmessaging.engine.tasks.Response;
import java.io.IOException;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.*;

class StoreMessageTaskRetainedReplacementTest {

  private final DestinationImpl destination = mock(DestinationImpl.class);
  private final Message message = mock(Message.class);
  private final StoreMessageTask task = new StoreMessageTask() {
    @Override
    public Response taskCall() {
      return null;
    }
  };

  @Test
  void replacementReleasesPreviousOwnershipAfterStore() throws Exception {
    when(message.isRetain()).thenReturn(true);
    when(destination.getRetainedIdentifier()).thenReturn(10L, 20L);
    task.storeMessage(destination, message);
    org.mockito.InOrder order = inOrder(destination);
    order.verify(destination).getRetainedIdentifier();
    order.verify(destination).addMessage(message);
    order.verify(destination).getRetainedIdentifier();
    order.verify(destination).releaseRetainedMessage(10L);
    verify(destination, never()).removeMessage(anyLong());
  }

  @Test
  void clearingRetainedStateReleasesPreviousOwnership() throws Exception {
    when(message.isRetain()).thenReturn(true);
    when(destination.getRetainedIdentifier()).thenReturn(10L, (Long) null);
    task.storeMessage(destination, message);
    verify(destination).releaseRetainedMessage(10L);
  }

  @Test
  void failedStoreDoesNotReleasePreviousOwnership() throws Exception {
    when(message.isRetain()).thenReturn(true);
    when(destination.getRetainedIdentifier()).thenReturn(10L);
    doThrow(new IOException("store failed")).when(destination).addMessage(message);
    assertThrows(IOException.class, () -> task.storeMessage(destination, message));
    verify(destination, never()).releaseRetainedMessage(anyLong());
  }
}
