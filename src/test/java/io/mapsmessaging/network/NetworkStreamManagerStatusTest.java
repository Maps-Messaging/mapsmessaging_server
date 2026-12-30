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

package io.mapsmessaging.network;

import io.mapsmessaging.dto.rest.system.Status;
import io.mapsmessaging.dto.rest.system.SubSystemStatusDTO;
import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.io.connection.state.Established;
import io.mapsmessaging.network.io.connection.state.WaitingForPoll;
import io.mapsmessaging.network.io.connection.state.WaitingForStart;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class NetworkStreamManagerStatusTest {

  @Test
  void empty_configuration_is_healthy() {
    SubSystemStatusDTO status = NetworkStreamManager.describeStreams(List.of(), 0, 0);
    assertEquals(Status.OK, status.getStatus());
    assertEquals("No streams configured", status.getComment());
  }

  @Test
  void stopped_takes_precedence_over_paused_unless_configuration_failed() {
    EndPointConnection source = mock(EndPointConnection.class);
    when(source.isPaused()).thenReturn(true);
    SubSystemStatusDTO stopped = NetworkStreamManager.describeStreams(List.of(source), 1, 0);
    assertEquals(Status.STOPPED, stopped.getStatus());
    assertNull(stopped.getComment());
    when(source.isRunning()).thenReturn(true);
    SubSystemStatusDTO paused = NetworkStreamManager.describeStreams(List.of(source), 1, 0);
    assertEquals(Status.PAUSED, paused.getStatus());
    assertNull(paused.getComment());
    assertEquals(Status.ERROR, NetworkStreamManager.describeStreams(List.of(source), 2, 1).getStatus());
    assertEquals(Status.ERROR, NetworkStreamManager.describeStreams(List.of(), 1, 1).getStatus());
  }

  @Test
  void polling_and_established_sources_are_healthy_using_one_state_read() {
    EndPointConnection polling = runningSource();
    EndPointConnection active = runningSource();
    when(polling.getState()).thenReturn(new WaitingForPoll(polling), new WaitingForStart(polling));
    when(active.getState()).thenReturn(new Established(active));
    SubSystemStatusDTO status = NetworkStreamManager.describeStreams(List.of(polling, active), 2, 0);
    assertEquals(Status.OK, status.getStatus());
    assertEquals("2 of 2 streams established; 0 configuration errors", status.getComment());
    verify(polling).getState();
    verify(active).getState();
  }

  @Test
  void initial_delay_warns_but_a_failed_source_without_an_established_peer_is_an_error() {
    EndPointConnection waiting = runningSource();
    when(waiting.getState()).thenReturn(new WaitingForStart(waiting));
    SubSystemStatusDTO pending = NetworkStreamManager.describeStreams(List.of(waiting), 1, 0);
    assertEquals(Status.WARN, pending.getStatus());
    assertEquals("0 of 1 streams established; 0 configuration errors; 1 awaiting initial connection", pending.getComment());
    assertEquals(Status.ERROR, NetworkStreamManager.describeStreams(List.of(waiting, runningSource()), 2, 0).getStatus());
    assertEquals(Status.ERROR, NetworkStreamManager.describeStreams(List.of(waiting), 2, 1).getStatus());
  }

  @Test
  void partial_availability_reports_configuration_errors() {
    EndPointConnection active = runningSource();
    when(active.getState()).thenReturn(new Established(active));
    SubSystemStatusDTO status = NetworkStreamManager.describeStreams(List.of(active), 2, 1);
    assertEquals(Status.WARN, status.getStatus());
    assertEquals("1 of 2 streams established; 1 configuration errors", status.getComment());
  }

  private EndPointConnection runningSource() {
    EndPointConnection source = mock(EndPointConnection.class);
    when(source.isRunning()).thenReturn(true);
    return source;
  }
}
