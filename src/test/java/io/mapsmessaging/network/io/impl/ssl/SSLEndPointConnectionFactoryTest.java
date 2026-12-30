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

import io.mapsmessaging.config.network.impl.TlsConfig;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.logging.Logger;
import io.mapsmessaging.security.ssl.SslHelper;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.times;

class SSLEndPointConnectionFactoryTest {

  @Test
  void outbound_engine_enables_hostname_verification_by_default() throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, null, null);

    SSLEngine sslEngine = SSLEndPointConnectionFactory.createClientEngine(context, "broker.example", 8883, true);

    Assertions.assertTrue(sslEngine.getUseClientMode());
    Assertions.assertEquals("broker.example", sslEngine.getPeerHost());
    Assertions.assertEquals(8883, sslEngine.getPeerPort());
    Assertions.assertEquals("HTTPS", sslEngine.getSSLParameters().getEndpointIdentificationAlgorithm());
  }

  @Test
  void stream_without_explicit_stores_uses_jvm_trust() throws Exception {
    TlsConfig config = new TlsConfig(new ConfigurationProperties());
    SSLContext context = SSLEndPointConnectionFactory.createClientContext(config.getSslConfig(), true, mock(Logger.class));
    SSLEngine engine = SSLEndPointConnectionFactory.createClientEngine(context, "earthquake.usgs.gov", 443,
        config.getSslConfig().isHostnameVerificationEnabled());

    Assertions.assertEquals("TLSv1.3", context.getProtocol());
    Assertions.assertTrue(engine.getUseClientMode());
    Assertions.assertEquals("HTTPS", engine.getSSLParameters().getEndpointIdentificationAlgorithm());
  }

  @Test
  void configured_trust_store_and_non_stream_connections_keep_existing_helper() throws Exception {
    TlsConfig config = new TlsConfig(new ConfigurationProperties());
    Logger logger = mock(Logger.class);
    SSLContext expected = SSLContext.getDefault();
    try (MockedStatic<SslHelper> helper = mockStatic(SslHelper.class)) {
      helper.when(() -> SslHelper.createContext(eq("TLSv1.3"), any(ConfigurationProperties.class), eq(logger))).thenReturn(expected);

      Assertions.assertSame(expected, SSLEndPointConnectionFactory.createClientContext(config.getSslConfig(), false, logger));
      config.getSslConfig().getTrustStore().setPath("custom-trust.jks");
      Assertions.assertSame(expected, SSLEndPointConnectionFactory.createClientContext(config.getSslConfig(), true, logger));
      helper.verify(() -> SslHelper.createContext(eq("TLSv1.3"), any(ConfigurationProperties.class), eq(logger)), times(2));
    }
  }

  @Test
  void outbound_engine_can_disable_hostname_verification() throws Exception {
    SSLContext context = SSLContext.getInstance("TLS");
    context.init(null, null, null);

    SSLEngine sslEngine = SSLEndPointConnectionFactory.createClientEngine(context, "broker.example", 8883, false);

    Assertions.assertNull(sslEngine.getSSLParameters().getEndpointIdentificationAlgorithm());
  }
}
