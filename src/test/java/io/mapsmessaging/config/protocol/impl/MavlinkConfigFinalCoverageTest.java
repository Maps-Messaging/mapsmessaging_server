package io.mapsmessaging.config.protocol.impl;

import com.google.gson.Gson;
import io.mapsmessaging.configuration.ConfigurationProperties;
import io.mapsmessaging.dto.rest.config.BaseConfigDTO;
import io.mapsmessaging.dto.rest.config.protocol.impl.MavlinkConfigDTO;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

class MavlinkConfigFinalCoverageTest {

  @Test
  void invalidLocalIdentitiesAreRejectedBeforeUpdatesMutateTheConfig() {
    MavlinkConfig config = new MavlinkConfig(new ConfigurationProperties());
    String originalDialect = config.getDialectName();
    for (Integer[] pair : List.of(new Integer[]{null, 1}, new Integer[]{1, null}, new Integer[]{0, 1}, new Integer[]{1, 0},
        new Integer[]{256, 1}, new Integer[]{1, 256}, new Integer[]{-1, 1})) {
      ConfigurationProperties input = new ConfigurationProperties();
      if (pair[0] != null) {
        input.put("systemId", pair[0]);
      }
      if (pair[1] != null) {
        input.put("componentId", pair[1]);
      }
      assertThrows(IllegalArgumentException.class, () -> new MavlinkConfig(input));
      MavlinkConfigDTO update = new MavlinkConfigDTO();
      update.setDialectName("changed");
      update.setSystemId(pair[0]);
      update.setComponentId(pair[1]);
      assertFalse(update.hasLocalMavlinkIdentity());
      assertThrows(IllegalArgumentException.class, () -> config.update(update));
      assertEquals(originalDialect, config.getDialectName());
      assertNull(config.getSystemId());
      assertNull(config.getComponentId());
    }
  }

  @Test
  void malformedIdsCannotBecomeAbsentOrTruncated() {
    for (Object invalid : List.of("", "bad", 1.5, 4294967297L)) {
      ConfigurationProperties input = new ConfigurationProperties();
      input.put("systemId", invalid);
      input.put("componentId", invalid);
      assertThrows(IllegalArgumentException.class, () -> new MavlinkConfig(input));
    }
  }

  @Test
  void localIdentityCanBeAddedAndRemovedAcrossSaveAndReload() {
    MavlinkConfig config = new MavlinkConfig(new ConfigurationProperties());
    assertFalse(config.hasLocalMavlinkIdentity());
    Gson gson = new Gson();
    MavlinkConfigDTO update = gson.fromJson("""
        {"systemId":1,"componentId":255}
        """, MavlinkConfigDTO.class);
    assertTrue(config.update(update));
    MavlinkConfig restored = new MavlinkConfig(config.toConfigurationProperties());
    assertTrue(restored.hasLocalMavlinkIdentity());
    assertEquals(1, restored.getSystemId());
    assertEquals(255, restored.getComponentId());
    assertTrue(restored.update(new MavlinkConfigDTO()));
    ConfigurationProperties saved = restored.toConfigurationProperties();
    assertFalse(saved.keySet().contains("systemId"));
    assertFalse(saved.keySet().contains("componentId"));
    assertFalse(new MavlinkConfig(saved).hasLocalMavlinkIdentity());
  }

  @Test
  void legacySourcesMigrateOnceAndAnExplicitEmptyCanonicalListWins() {
    ConfigurationProperties input = new ConfigurationProperties();
    input.put("knownSources", List.of(Map.of("systemId", 24, "componentId", 7, "acceptedMessageIds", List.of(33))));
    ConfigurationProperties saved = new MavlinkConfig(input).toConfigurationProperties();
    assertFalse(saved.keySet().contains("knownSources"));
    MavlinkConfig restored = new MavlinkConfig(saved);
    assertFalse(restored.hasLocalMavlinkIdentity());
    assertEquals(24, restored.getAcceptedSources().getFirst().getSystemId());
    assertEquals(7, restored.getAcceptedSources().getFirst().getComponentId());
    assertEquals(List.of(33), restored.getAcceptedSources().getFirst().getAcceptedMessageIds());
    input.put("acceptedSources", List.of());
    assertTrue(new MavlinkConfig(input).getAcceptedSources().isEmpty());
  }

  @Test
  void unsupportedAndBlankMessageIdRepresentationsProduceEmptyLists() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("acceptedMessageIds", 42);
    properties.put("rejectedMessageIds", "   ");

    MavlinkConfig config = new MavlinkConfig(properties);

    assertTrue(config.getAcceptedMessageIds().isEmpty());
    assertTrue(config.getRejectedMessageIds().isEmpty());
  }

  @Test
  void mapAcceptedSourceDefaultsMissingIdentityValuesAndParsesMessageLists() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put(
        "acceptedSources",
        List.of(
            Map.of(
                "acceptedMessageIds", "1,2",
                "rejectedMessageIds", "3,4")));

    MavlinkConfig config = new MavlinkConfig(properties);

    assertEquals(1, config.getAcceptedSources().size());
    assertEquals(0, config.getAcceptedSources().getFirst().getSystemId());
    assertEquals(0, config.getAcceptedSources().getFirst().getComponentId());
    assertEquals(List.of(1, 2), config.getAcceptedSources().getFirst().getAcceptedMessageIds());
    assertEquals(List.of(3, 4), config.getAcceptedSources().getFirst().getRejectedMessageIds());
  }

  @Test
  void acceptedSourcesRoundTripThroughConfigurationProperties() {
    ConfigurationProperties source = new ConfigurationProperties();
    source.put("systemId", 12);
    source.put("componentId", 34);
    source.put("acceptedMessageIds", "1,2");
    source.put("rejectedMessageIds", "9");

    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("acceptedSources", List.of(source));
    properties.put("acceptedMessageIds", "10");
    properties.put("rejectedMessageIds", "11");

    MavlinkConfig restored =
        new MavlinkConfig(new MavlinkConfig(properties).toConfigurationProperties());

    assertEquals(List.of(10), restored.getAcceptedMessageIds());
    assertEquals(List.of(11), restored.getRejectedMessageIds());
    assertEquals(12, restored.getAcceptedSources().getFirst().getSystemId());
    assertEquals(34, restored.getAcceptedSources().getFirst().getComponentId());
  }

  @Test
  void updateConvertsNullCollectionsToEmptyCopiesAndRejectsUnrelatedDto() {
    ConfigurationProperties properties = new ConfigurationProperties();
    properties.put("acceptedMessageIds", List.of(1));
    properties.put("rejectedMessageIds", List.of(2));
    MavlinkConfig config = new MavlinkConfig(properties);

    MavlinkConfigDTO update = new MavlinkConfigDTO();
    update.setAcceptedMessageIds(null);
    update.setRejectedMessageIds(null);
    update.setAcceptedSources(null);

    assertTrue(config.update(update));
    assertNotNull(config.getAcceptedMessageIds());
    assertNotNull(config.getRejectedMessageIds());
    assertNotNull(config.getAcceptedSources());
    assertTrue(config.getAcceptedMessageIds().isEmpty());
    assertTrue(config.getRejectedMessageIds().isEmpty());
    assertTrue(config.getAcceptedSources().isEmpty());
    assertFalse(config.update(new BaseConfigDTO()));
  }
}