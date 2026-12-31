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

package io.mapsmessaging.network.protocol.impl.cot;

import java.io.ByteArrayInputStream;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamConstants;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;

/** Inspect only the CoT envelope; application events remain byte-for-byte passthrough. */
record CotControlEvent(String uid, String type) {

  static final String PING = "t-x-c-t";
  static final String PONG = "t-x-c-t-r";
  private static final ThreadLocal<XMLInputFactory> FACTORIES = ThreadLocal.withInitial(() -> {
    XMLInputFactory factory = XMLInputFactory.newDefaultFactory();
    factory.setProperty(XMLInputFactory.SUPPORT_DTD, false);
    factory.setProperty(XMLInputFactory.IS_SUPPORTING_EXTERNAL_ENTITIES, false);
    return factory;
  });

  static CotControlEvent inspect(byte[] xml) {
    try {
      XMLStreamReader reader = FACTORIES.get().createXMLStreamReader(new ByteArrayInputStream(xml));
      try {
        if (reader.nextTag() == XMLStreamConstants.START_ELEMENT && "event".equals(reader.getLocalName())) {
          String type = reader.getAttributeValue("", "type");
          if (PING.equals(type) || PONG.equals(type)) {
            String uid = reader.getAttributeValue("", "uid");
            if (uid != null && !uid.isBlank()) {
              return new CotControlEvent(uid, type);
            }
          }
        }
      } finally {
        reader.close();
      }
    } catch (XMLStreamException ignored) {
      // Keep the existing permissive raw event publication behaviour for unrecognised envelopes.
    }
    return null;
  }
}
