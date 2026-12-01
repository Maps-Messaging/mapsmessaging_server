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

package io.mapsmessaging.network.protocol.impl.mqtt.listeners;

import io.mapsmessaging.api.Session;
import io.mapsmessaging.network.protocol.impl.mqtt.MQTTProtocol;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MQTTPacket;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MalformedException;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubComp;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubRel;

import java.io.IOException;
import java.util.concurrent.CompletableFuture;

public class PubRelListener extends PacketListener {

  @Override
  public MQTTPacket handlePacket(MQTTPacket mqttPacket, Session session, EndPoint endPoint, Protocol protocol) throws MalformedException {
    PubRel pubRel = (PubRel) mqttPacket;
    int packetId = pubRel.getPacketIdentifier();
    CompletableFuture<Void> completion = session.commitInboundTransaction(packetId);
    PubComp pubComp = new PubComp(packetId);
    if (completion == null) {
      return pubComp;
    }
    MQTTProtocol mqtt = (MQTTProtocol) protocol;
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
