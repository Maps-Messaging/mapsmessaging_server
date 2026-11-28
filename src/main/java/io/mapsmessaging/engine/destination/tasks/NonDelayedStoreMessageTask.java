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
import io.mapsmessaging.engine.destination.subscription.DestinationSubscriptionManager;
import io.mapsmessaging.engine.tasks.FutureResponse;
import io.mapsmessaging.engine.tasks.LongResponse;
import io.mapsmessaging.engine.tasks.Response;

import java.util.concurrent.Future;

public class NonDelayedStoreMessageTask extends StoreMessageTask {

  private final DestinationImpl destination;
  private final Message message;
  private final DestinationSubscriptionManager subscriptionManager;
  private final boolean asynchronous;

  public NonDelayedStoreMessageTask(DestinationImpl destination, DestinationSubscriptionManager subscriptionManager, Message message) {
    this(destination, subscriptionManager, message, false);
  }

  public NonDelayedStoreMessageTask(DestinationImpl destination, DestinationSubscriptionManager subscriptionManager, Message message, boolean asynchronous) {
    super();
    this.destination = destination;
    this.message = message;
    this.subscriptionManager = subscriptionManager;
    this.asynchronous = asynchronous;
  }

  @Override
  public Response taskCall() throws Exception {
    destination.getStats().messagePublished();
    if (subscriptionManager.hasSubscriptions() || message.isRetain()) {
      storeMessage(destination, message);
      SubscriptionUpdateTask update = new SubscriptionUpdateTask(destination, subscriptionManager, message);
      Future<Response> response = asynchronous ? destination.submitSubscriptionAsync(update) : destination.submit(update);
      return new FutureResponse(response);
    }
    // We are also complete here, no queue required
    destination.getStats().noInterest();
    return new LongResponse(0);
  }
}
