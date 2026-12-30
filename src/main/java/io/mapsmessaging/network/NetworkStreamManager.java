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

import io.mapsmessaging.config.NetworkStreamManagerConfig;
import io.mapsmessaging.dto.rest.config.network.EndPointConnectionServerConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.StreamProtocolConfigDTO;
import io.mapsmessaging.dto.rest.system.Status;
import io.mapsmessaging.dto.rest.system.SubSystemStatusDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.logging.ServerLogMessages;
import io.mapsmessaging.network.io.EndPointConnectionFactory;
import io.mapsmessaging.network.io.connection.EndPointConnection;
import io.mapsmessaging.network.io.connection.state.State;
import io.mapsmessaging.network.io.connection.state.StreamEstablishing;
import io.mapsmessaging.network.io.connection.state.WaitingForPoll;
import io.mapsmessaging.network.io.connection.state.WaitingForStart;
import io.mapsmessaging.network.io.impl.SelectorLoadManager;
import io.mapsmessaging.network.protocol.Protocol;
import io.mapsmessaging.network.protocol.ProtocolFactory;
import io.mapsmessaging.utilities.Agent;
import io.mapsmessaging.utilities.service.Service;
import io.mapsmessaging.utilities.service.ServiceManager;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ThreadLocalRandom;

public class NetworkStreamManager implements Agent, ServiceManager {

  private final Logger logger = LoggerFactory.getLogger(NetworkStreamManager.class);
  private final SelectorLoadManager selectors;
  private final NetworkStreamManagerConfig config;
  private final List<EndPointConnectionFactory> factories = new ArrayList<>();
  private final List<EndPointConnection> connections = new CopyOnWriteArrayList<>();
  private boolean initialised;
  private volatile int configurationErrors;

  public NetworkStreamManager(SelectorLoadManager selectors) {
    this.selectors = selectors;
    config = NetworkStreamManagerConfig.getInstance();
    ServiceLoader.load(EndPointConnectionFactory.class).forEach(factories::add);
  }

  private void initialise() {
    if (initialised) {
      return;
    }
    initialised = true;
    if (config.getData().isEmpty()) {
      return;
    }
    if (new ProtocolFactory("stream").getBoundedProtocol() == null) {
      configurationErrors = config.getData().size();
      logger.log(ServerLogMessages.NETWORK_STREAM_PROTOCOL_UNAVAILABLE, configurationErrors);
      return;
    }
    for (EndPointConnectionServerConfigDTO source : config.getData()) {
      try {
        if (!"stream".equalsIgnoreCase(source.getProtocols()) || source.getEndPointConfig() == null
            || source.isPluginConnection() || !source.getLinkConfigs().isEmpty()) {
          throw new IllegalArgumentException("Stream source requires a single stream protocol and no messaging links");
        }
        if (!(source.getProtocolConfig("stream") instanceof StreamProtocolConfigDTO streamConfig) || streamConfig.getInitialDelay() < -1) {
          throw new IllegalArgumentException("Invalid stream configuration or initialDelay");
        }
        EndPointURL url = new EndPointURL(StreamSourceAddress.transportUrl(source.getUrl()));
        EndPointConnectionFactory factory = factories.stream()
            .filter(candidate -> candidate.getName().equals(url.getProtocol()))
            .findFirst()
            .orElseThrow(() -> new IllegalArgumentException("No endpoint connection factory for " + url.getProtocol()));
        EndPointConnection connection = new EndPointConnection(url, source, factory, selectors, null);
        connection.setEstablishingStateFactory(() -> new StreamEstablishing(connection));
        connections.add(connection);
      } catch (RuntimeException failure) {
        configurationErrors++;
        logger.log(ServerLogMessages.NETWORK_STREAM_CONFIGURATION_FAILED, failure, source.getName());
      }
    }
  }

  @Override
  public synchronized void start() {
    initialise();
    for (EndPointConnection connection : connections) {
      StreamProtocolConfigDTO streamConfig = (StreamProtocolConfigDTO) connection.getProperties().getProtocolConfig("stream");
      connection.start(resolveInitialDelay(streamConfig.getInitialDelay()));
    }
  }

  static long resolveInitialDelay(long configuredDelay) {
    if (configuredDelay < -1) {
      throw new IllegalArgumentException("initialDelay must be -1 or nonnegative");
    }
    return configuredDelay == -1 ? ThreadLocalRandom.current().nextLong(10000, 30001) : configuredDelay;
  }

  @Override
  public synchronized void stop() {
    connections.forEach(EndPointConnection::stop);
  }

  public synchronized void pause() {
    for (EndPointConnection connection : connections) {
      connection.pause();
      Protocol protocol = connection.getProtocol();
      if (protocol != null) {
        try {
          protocol.close();
        } catch (IOException failure) {
          logger.log(ServerLogMessages.NETWORK_STREAM_CLOSE_FAILED, failure);
        }
      }
    }
  }

  public synchronized void resume() {
    connections.forEach(EndPointConnection::resume);
  }

  @Override
  public SubSystemStatusDTO getStatus() {
    SubSystemStatusDTO status = describeStreams(connections, config.getData().size(), configurationErrors);
    status.setName(getName());
    return status;
  }

  static SubSystemStatusDTO describeStreams(List<EndPointConnection> sources, int total, int errors) {
    SubSystemStatusDTO status = new SubSystemStatusDTO();
    if (total == 0) {
      status.setStatus(Status.OK);
      status.setComment("No streams configured");
      return status;
    }

    int established = 0;
    int waiting = 0;
    boolean anyRunning = false;
    boolean allPaused = true;
    for (EndPointConnection source : sources) {
      boolean running = source.isRunning();
      boolean paused = source.isPaused();
      anyRunning |= running;
      allPaused &= paused;
      if (!running || paused) {
        continue;
      }
      State state = source.getState();
      if (state instanceof WaitingForPoll || (state != null && "Established".equals(state.getName()))) {
        established++;
      } else if (state instanceof WaitingForStart) {
        waiting++;
      }
    }

    if (errors == 0 && !sources.isEmpty() && (!anyRunning || allPaused)) {
      status.setStatus(anyRunning ? Status.PAUSED : Status.STOPPED);
      return status;
    }
    if (established == total) {
      status.setStatus(Status.OK);
    } else if (established == 0 && (waiting != total || errors != 0)) {
      status.setStatus(Status.ERROR);
    } else {
      status.setStatus(Status.WARN);
    }
    status.setComment(established + " of " + total + " streams established; " + errors + " configuration errors"
        + (waiting == 0 ? "" : "; " + waiting + " awaiting initial connection"));
    return status;
  }

  @Override
  public String getName() {
    return "Network Stream Manager";
  }

  @Override
  public String getDescription() {
    return "Ingests configured external data streams through existing endpoint connections";
  }

  @Override
  public Iterator<Service> getServices() {
    return new ArrayList<Service>(factories).iterator();
  }
}
