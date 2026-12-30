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

package io.mapsmessaging.network.io.impl.ssl;

import io.mapsmessaging.config.Config;
import io.mapsmessaging.config.network.KeyStoreConfig;
import io.mapsmessaging.config.network.impl.TlsConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.network.SslConfigDTO;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.logging.LoggerFactory;
import io.mapsmessaging.network.EndPointURL;
import io.mapsmessaging.network.io.EndPoint;
import io.mapsmessaging.network.io.EndPointConnectedCallback;
import io.mapsmessaging.network.io.EndPointConnectionFactory;
import io.mapsmessaging.network.io.EndPointServerStatus;
import io.mapsmessaging.network.io.impl.SelectorLoadManager;
import io.mapsmessaging.security.ssl.SslHelper;

import javax.net.ssl.KeyManager;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLParameters;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.SocketChannel;
import java.security.GeneralSecurityException;
import java.util.List;

public class SSLEndPointConnectionFactory implements EndPointConnectionFactory {

  private final Logger logger = LoggerFactory.getLogger(SSLEndPointConnectionFactory.class);

  // We need to open a socket, it's a socket library so we can ignore this issue
  @java.lang.SuppressWarnings({"squid:S4818", "squid:S2095"})
  @Override
  public EndPoint connect(EndPointURL url, SelectorLoadManager selector, EndPointConnectedCallback callback, EndPointServerStatus endPointServerStatus, List<String> jmxPath)
      throws IOException {
    TlsConfig securityProps = (TlsConfig) endPointServerStatus.getConfig().getEndPointConfig();
    boolean streamSource = "stream".equalsIgnoreCase(endPointServerStatus.getConfig().getProtocols());
    SSLContext context = createClientContext(securityProps.getSslConfig(), streamSource, logger);
    SSLEngine engine = createClientEngine(
        context,
        url.getHost(),
        url.getPort(),
        securityProps.getSslConfig().isHostnameVerificationEnabled());

    SocketChannel channel = SocketChannel.open();
    boolean endpointCreated = false;
    try {
      InetSocketAddress address = new InetSocketAddress(url.getHost(), url.getPort());
      channel.configureBlocking(true);
      channel.socket().connect(address, securityProps.getTimeout());
      channel.configureBlocking(false);

      EndPoint endPoint = new SSLEndPoint(generateID(), engine, channel, selector.allocate(), callback, endPointServerStatus, jmxPath);
      endpointCreated = true;
      return endPoint;
    } finally {
      if (!endpointCreated) {
        channel.close();
      }
    }
  }

  static SSLContext createClientContext(SslConfigDTO config, boolean streamSource, Logger logger) throws IOException {
    // Public stream feeds need server authentication, not a local client certificate.
    // Leave explicitly configured stores, CRLs and all other protocols on the existing path.
    if (streamSource && usesDefaultStores(config)) {
      try {
        SSLContext context = SSLContext.getInstance(config.getContext());
        context.init(new KeyManager[0], null, null);
        return context;
      } catch (GeneralSecurityException failure) {
        throw new IOException("Unable to initialise stream TLS context", failure);
      }
    }
    return SslHelper.createContext(config.getContext(), ((Config) config).toConfigurationProperties(), logger);
  }

  private static boolean usesDefaultStores(SslConfigDTO config) {
    KeyStoreConfig defaults = new KeyStoreConfig(new ConfigurationProperties());
    return (config.getKeyStore() == null || defaults.equals(config.getKeyStore()))
        && (config.getTrustStore() == null || defaults.equals(config.getTrustStore()))
        && (config.getCrlUrl() == null || config.getCrlUrl().isEmpty());
  }

  static SSLEngine createClientEngine(SSLContext context, String host, int port, boolean hostnameVerificationEnabled) {
    SSLEngine engine = context.createSSLEngine(host, port);
    engine.setUseClientMode(true);
    if (hostnameVerificationEnabled) {
      SSLParameters sslParameters = engine.getSSLParameters();
      sslParameters.setEndpointIdentificationAlgorithm("HTTPS");
      engine.setSSLParameters(sslParameters);
    }
    return engine;
  }

  @Override
  public String getName() {
    return "ssl";
  }

  @Override
  public String getDescription() {
    return "SSL connection end point factory";
  }

}