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
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.impl.mqtt.MQTTProtocol;
import io.mapsmessaging.network.protocol.impl.mqtt.PacketIdentifierMap;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MQTTPacket;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.MalformedException;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubRec;
import io.mapsmessaging.network.protocol.impl.mqtt.packet.PubRel;

public class PubRecListener extends PacketListener {

  @Override
  public MQTTPacket handlePacket(MQTTPacket mqttPacket, Session session, EndPoint endPoint, Protocol protocol) throws MalformedException {
    PubRec pubRec = (PubRec) mqttPacket;
    var manager = ((MQTTProtocol) protocol).getPacketIdManager();
    int qos = manager.getPacketQos(pubRec.getPacketIdentifier());
    if ((manager.hasDeliveryStore() || qos != 0) && qos != 2) {
      return null;
    }
    PacketIdentifierMap mapping = manager.receivedPacket(pubRec.getPacketIdentifier());
    if (mapping != null) {
      boolean accepted = manager.isAwaitingPubComp(pubRec.getPacketIdentifier());
      manager.markAwaitingPubComp(pubRec.getPacketIdentifier());
      if (manager.hasDeliveryStore()) {
        ((MQTTProtocol) protocol).sendPubRelAfterBrokerAck(pubRec.getPacketIdentifier());
        return null;
      }
      if (!accepted && mapping.getSubscription() != null)
        mapping.getSubscription().ackReceived(mapping.getMessageId());
      return new PubRel(mapping.getPacketIdentifier());
    }
    throw new MalformedException("No known packet identifier found :" + pubRec.getPacketIdentifier());
  }
}
