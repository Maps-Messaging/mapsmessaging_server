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

package io.mapsmessaging.config.protocol.impl;

import io.mapsmessaging.BuildInfo;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.protocol.impl.CotGatewayIdentityDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.CotProtocolConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.NmeaConfigDTO;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class CotProtocolConfigTest {

  @Test
  void emptyConfigurationUsesDtoDefaults() {
    CotProtocolConfig config = new CotProtocolConfig(new ConfigurationProperties());

    assertEquals("cot", config.getType());
    assertEquals("", config.getTakHostname());
    assertEquals(8088, config.getTakPort());
    assertFalse(config.isTakTlsEnabled());
    assertEquals("TLSv1.2", config.getTakTlsContext());
    assertEquals(30_000, config.getPingIntervalMillis());
    assertNull(config.getTakKeyStore());
    assertNull(config.getTakTrustStore());
    CotGatewayIdentityDTO identity = config.getGatewayIdentity();
    assertTrue(identity.isEnabled());
    assertEquals(10_000, identity.getAnnouncementIntervalMillis());
    assertEquals("MAPS-TAK-GATEWAY", identity.getUid());
    assertEquals("MAPS-TAK", identity.getCallsign());
    assertEquals("Gateway", identity.getDevice());
    assertEquals("MapsMessaging", identity.getPlatform());
    assertEquals("Java", identity.getOs());
    assertEquals(BuildInfo.getBuildVersion(), identity.getVersion());
    assertNull(identity.configuredVersion());
    ConfigurationProperties packed = (ConfigurationProperties) config.toConfigurationProperties().get("gatewayIdentity");
    assertFalse(packed.containsKey("version"));
    assertEquals(identity, new CotProtocolConfig(config.toConfigurationProperties()).getGatewayIdentity());
  }

  @Test
  void configuredValuesAndStoresAreLoadedAndPacked() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("takHostname", "tak.example.org");
    properties.put("takPort", 9000);
    properties.put("takTlsEnabled", true);
    properties.put("takTlsContext", "TLSv1.3");

    ConfigurationProperties keyStore = new ConfigurationProperties();
    keyStore.put("type", "PKCS12");
    keyStore.put("path", "/tmp/client.p12");
    properties.put("takKeyStore", keyStore);

    ConfigurationProperties trustStore = new ConfigurationProperties();
    trustStore.put("type", "JKS");
    trustStore.put("path", "/tmp/trust.jks");
    properties.put("takTrustStore", trustStore);

    CotProtocolConfig config = new CotProtocolConfig(properties);

    assertEquals("tak.example.org", config.getTakHostname());
    assertEquals(9000, config.getTakPort());
    assertTrue(config.isTakTlsEnabled());
    assertEquals("TLSv1.3", config.getTakTlsContext());
    assertEquals("/tmp/client.p12", config.getTakKeyStore().getPath());
    assertEquals("/tmp/trust.jks", config.getTakTrustStore().getPath());

    ConfigurationProperties packed = config.toConfigurationProperties();
    assertEquals("tak.example.org", packed.getProperty("takHostname"));
    assertEquals(9000, packed.getIntProperty("takPort", -1));
    assertTrue(packed.getBooleanProperty("takTlsEnabled", false));
    assertEquals("TLSv1.3", packed.getProperty("takTlsContext"));
    assertTrue(packed.get("takKeyStore") instanceof ConfigurationProperties);
    assertTrue(packed.get("takTrustStore") instanceof ConfigurationProperties);
  }

  @Test
  void gateway_identity_loads_packs_updates_and_can_be_reset() {
    ConfigurationProperties identity = new ConfigurationProperties();
    identity.put("uid", "MAPS-SYD-GATEWAY");
    identity.put("callsign", "MAPS-SYD");
    identity.put("device", "Gateway");
    identity.put("platform", "MapsMessaging");
    identity.put("os", "Java");
    identity.put("version", "4.6.0");
    identity.put("announcementIntervalMillis", 5000);
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("gatewayIdentity", identity);
    CotProtocolConfig config = new CotProtocolConfig(properties);
    assertEquals("MAPS-SYD-GATEWAY", config.getGatewayIdentity().getUid());
    assertEquals("MAPS-SYD", config.getGatewayIdentity().getCallsign());
    assertEquals(5000, config.getGatewayIdentity().getAnnouncementIntervalMillis());
    assertEquals(config.getGatewayIdentity(), new CotProtocolConfig(config.toConfigurationProperties()).getGatewayIdentity());
    CotProtocolConfig empty = new CotProtocolConfig(new ConfigurationProperties());
    assertTrue(empty.update(config));
    assertEquals(config.getGatewayIdentity(), empty.getGatewayIdentity());
    assertFalse(empty.update(config));
    assertTrue(empty.update(new CotProtocolConfigDTO()));
    assertEquals(new CotGatewayIdentityDTO(), empty.getGatewayIdentity());
  }

  @Test
  void partial_gateway_identity_overrides_only_supplied_fields() {
    ConfigurationProperties properties = new ConfigurationProperties();
    ConfigurationProperties identity = new ConfigurationProperties();
    identity.put("uid", "gateway");
    properties.put("gatewayIdentity", identity);
    CotProtocolConfig config = new CotProtocolConfig(properties);
    assertEquals("gateway", config.getGatewayIdentity().getUid());
    assertEquals("MAPS-TAK", config.getGatewayIdentity().getCallsign());
    assertEquals(BuildInfo.getBuildVersion(), config.getGatewayIdentity().getVersion());
    identity.put("enabled", false);
    CotProtocolConfig disabled = new CotProtocolConfig(properties);
    assertFalse(disabled.getGatewayIdentity().isEnabled());
    assertFalse(new CotProtocolConfig(disabled.toConfigurationProperties()).getGatewayIdentity().isEnabled());
  }

  @Test
  void blank_enabled_gateway_identity_is_rejected() {
    ConfigurationProperties properties = new ConfigurationProperties();
    ConfigurationProperties identity = new ConfigurationProperties();
    identity.put("uid", " ");
    properties.put("gatewayIdentity", identity);
    assertThrows(IllegalArgumentException.class, () -> new CotProtocolConfig(properties));
  }

  @Test
  void gateway_announcement_interval_can_disable_refresh_but_must_precede_stale_time() {
    ConfigurationProperties properties = new ConfigurationProperties();
    ConfigurationProperties identity = new ConfigurationProperties();
    properties.put("gatewayIdentity", identity);
    identity.put("announcementIntervalMillis", 0);
    CotProtocolConfig initialOnly = new CotProtocolConfig(properties);
    assertEquals(0, initialOnly.getGatewayIdentity().getAnnouncementIntervalMillis());
    assertEquals(initialOnly.getGatewayIdentity(), new CotProtocolConfig(initialOnly.toConfigurationProperties()).getGatewayIdentity());
    identity.put("announcementIntervalMillis", 30_000);
    assertThrows(IllegalArgumentException.class, () -> new CotProtocolConfig(properties));
    identity.put("announcementIntervalMillis", -1);
    assertThrows(IllegalArgumentException.class, () -> new CotProtocolConfig(properties));
  }

  @Test
  void ping_interval_loads_packs_updates_and_rejects_negative_values() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("pingIntervalMillis", 0);
    CotProtocolConfig disabled = new CotProtocolConfig(properties);
    assertEquals(0, disabled.getPingIntervalMillis());
    assertEquals(0, new CotProtocolConfig(disabled.toConfigurationProperties()).getPingIntervalMillis());
    CotProtocolConfig config = new CotProtocolConfig(new ConfigurationProperties());
    assertTrue(config.update(disabled));
    assertEquals(0, config.getPingIntervalMillis());
    assertFalse(config.update(disabled));
    properties.put("pingIntervalMillis", -1);
    assertThrows(IllegalArgumentException.class, () -> new CotProtocolConfig(properties));
    assertThrows(IllegalArgumentException.class, () -> new CotProtocolConfigDTO().setPingIntervalMillis(-1));
  }

  @Test
  void updateReportsOnlyActualChanges() {
    CotProtocolConfig config = new CotProtocolConfig(new ConfigurationProperties());
    CotProtocolConfigDTO updated = new CotProtocolConfigDTO();
    updated.setTakHostname("tak.internal");
    updated.setTakPort(9443);
    updated.setTakTlsEnabled(true);
    updated.setTakTlsContext("TLSv1.3");

    assertTrue(config.update(updated));
    assertEquals("tak.internal", config.getTakHostname());
    assertEquals(9443, config.getTakPort());
    assertTrue(config.isTakTlsEnabled());
    assertEquals("TLSv1.3", config.getTakTlsContext());

    assertFalse(config.update(updated));
    assertFalse(config.update(new NmeaConfigDTO()));
  }
}
