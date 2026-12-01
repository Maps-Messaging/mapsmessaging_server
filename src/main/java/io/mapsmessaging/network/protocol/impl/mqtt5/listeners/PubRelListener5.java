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

package io.mapsmessaging.network.protocol.impl.mqtt5.listeners;

import io.mapsmessaging.api.Session;
import io.mapsmessaging.network.protocol.impl.mqtt5.MQTT5Protocol;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.MQTTPacket5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.PubComp5;
import io.mapsmessaging.network.protocol.impl.mqtt5.packet.PubRel5;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

public class PubRelListener5 extends PacketListener5 {

  @Override
  public MQTTPacket5 handlePacket(MQTTPacket5 mqttPacket, Session session, EndPoint endPoint, Protocol protocol) {
    PubRel5 pubRel = (PubRel5) mqttPacket;
    int packetId = pubRel.getPacketIdentifier();
    CompletableFuture<Void> completion = session.commitInboundTransaction(packetId);
    PubComp5 pubComp = new PubComp5(packetId);
    if (completion == null) {
      return pubComp;
    }
    MQTT5Protocol mqtt = (MQTT5Protocol) protocol;
    completion.whenComplete((ignored, failure) -> {
      if (!mqtt.isDeliverySessionActive(session) || !session.ownsInboundTransactions()) {
        return;
      }
      if (failure != null) {
        try {
          protocol.close();
        } catch (IOException ignoredClose) {
          // Already handling a failed transaction.
        }
      } else {
        pubComp.setCallback(() -> session.acknowledgeInboundTransaction(packetId, completion));
        mqtt.writeFrame(pubComp);
      }
    });
    return null;
  }
}
