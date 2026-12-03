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

package io.mapsmessaging.network.io;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import io.mapsmessaging.dto.rest.config.network.EndPointServerConfigDTO;
import io.mapsmessaging.dto.rest.stats.LinkedMovingAverageRecordDTO;
import io.mapsmessaging.utilities.stats.StatsType;
import org.junit.jupiter.api.Test;

class EndPointServerStatusTest {

  @Test
  void byteCountersTrackCorrectDirection() {
    EndPointServerStatus status = createStatus(StatsType.NONE);
    long sentBefore = EndPointServerStatus.SystemTotalBytesSent.sum();
    long receivedBefore = EndPointServerStatus.SystemTotalBytesReceived.sum();

    status.updateBytesSent(123);
    assertEquals(123, status.getTotalBytesSent());
    assertEquals(0, status.getTotalBytesRead());
    assertEquals(sentBefore + 123, EndPointServerStatus.SystemTotalBytesSent.sum());
    assertEquals(receivedBefore, EndPointServerStatus.SystemTotalBytesReceived.sum());

    status.updateBytesRead(456);
    assertEquals(123, status.getTotalBytesSent());
    assertEquals(456, status.getTotalBytesRead());
    assertEquals(sentBefore + 123, EndPointServerStatus.SystemTotalBytesSent.sum());
    assertEquals(receivedBefore + 456, EndPointServerStatus.SystemTotalBytesReceived.sum());
  }

  @Test
  void movingAverageRecordsIdentifyCorrectMetric() {
    EndPointServerStatus status = createStatus(StatsType.FULL);
    status.updateBytesSent(123);
    status.updateBytesRead(456);
    status.incrementPacketsSent();
    status.incrementPacketsRead();
    status.incrementPacketsRead();

    assertMetric(status.getAverageBytesSent(), "Total Sent Bytes", "Bytes", 123);
    assertMetric(status.getAverageBytesRead(), "Total Read Bytes", "Bytes", 456);
    assertMetric(status.getAveragePacketsSent(), "Total Sent Packets", "Packets", 1);
    assertMetric(status.getAveragePacketsRead(), "Total Read Packets", "Packets", 2);
  }

  @Test
  void movingAverageRecordsRemainAbsentForBasicAndDisabledStats() {
    for (StatsType type : new StatsType[]{StatsType.BASIC, StatsType.NONE}) {
      EndPointServerStatus status = createStatus(type);
      assertNull(status.getAverageBytesSent());
      assertNull(status.getAverageBytesRead());
      assertNull(status.getAveragePacketsSent());
      assertNull(status.getAveragePacketsRead());
    }
  }

  private void assertMetric(LinkedMovingAverageRecordDTO record, String name, String units, long count) {
    assertEquals(name, record.getName());
    assertEquals(units, record.getUnitName());
    assertEquals(count, record.getCurrent());
  }

  private EndPointServerStatus createStatus(StatsType type) {
    return new EndPointServerStatus(null, type) {
      @Override
      public EndPointServerConfigDTO getConfig() {
        return null;
      }

      @Override
      public void handleNewEndPoint(EndPoint endPoint) {
      }

      @Override
      public void handleCloseEndPoint(EndPoint endPoint) {
      }
    };
  }
}
