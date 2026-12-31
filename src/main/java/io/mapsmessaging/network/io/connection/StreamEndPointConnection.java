/*
 * Copyright [ 2024 - 2026 ] MapsMessaging B.V.
 * Licensed under the Apache License, Version 2.0 with the Commons Clause.
 */
package io.mapsmessaging.network.io.connection;

import io.mapsmessaging.dto.rest.config.network.EndPointConnectionServerConfigDTO;
import io.mapsmessaging.network.EndPointURL;
import io.mapsmessaging.network.StreamDestinationManager;
import io.mapsmessaging.network.io.EndPointConnectionFactory;
import io.mapsmessaging.network.io.impl.SelectorLoadManager;

/** Carries the stream manager's shared topic lifecycle across transient protocol connections. */
public final class StreamEndPointConnection extends EndPointConnection {

  private final StreamDestinationManager streamDestinations;

  public StreamEndPointConnection(EndPointURL url, EndPointConnectionServerConfigDTO source, EndPointConnectionFactory factory,
      SelectorLoadManager selectors, StreamDestinationManager streamDestinations) {
    super(url, source, factory, selectors, null);
    this.streamDestinations = streamDestinations;
  }

  public StreamDestinationManager getStreamDestinations() {
    return streamDestinations;
  }
}
