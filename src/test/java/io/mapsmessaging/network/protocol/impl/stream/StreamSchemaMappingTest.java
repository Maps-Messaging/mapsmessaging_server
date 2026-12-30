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

package io.mapsmessaging.network.protocol.impl.stream;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import io.mapsmessaging.engine.schema.SchemaManager;
import io.mapsmessaging.schemas.config.SchemaConfig;
import io.mapsmessaging.schemas.formatters.MessageFormatter;
import io.mapsmessaging.schemas.formatters.ParseException;
import io.mapsmessaging.schemas.formatters.ParseMode;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StreamSchemaMappingTest {

  @Test
  void resolvesRegisteredNameAndUsesExistingFormatterForNamespace() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    MessageFormatter formatter = mock(MessageFormatter.class);
    SchemaConfig schema = schema();
    when(manager.getSchemaByName("vessel")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(formatter);
    when(manager.getDefaultParseMode()).thenReturn(ParseMode.IGNORE);
    byte[] payload = {1, 2, 3};
    JsonObject decoded = JsonParser.parseString("{\"position\":{\"mmsi\":123456789},\"type\":\"position\"}").getAsJsonObject();
    when(formatter.parseToJson(payload, ParseMode.IGNORE)).thenReturn(decoded);

    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "vessel", "/{source}/{position.mmsi}/{type}", "ais");
    JsonElement json = mapping.decode(payload);

    assertTrue(mapping.isDynamic());
    assertSame(decoded, json);
    assertEquals("/ais/123456789/position", mapping.topicFor(json));
    assertEquals(schema.getUniqueId(), mapping.getSchemaId());
    assertFalse(mapping.hasEventQuery());
    assertEquals(schema.getUniqueId(), mapping.getOutputSchemaId());
    assertArrayEquals(new byte[]{1, 2, 3}, payload);
    verify(manager).getSchema("vessel");
    verify(manager).getSchemaByName("vessel");
    verify(manager).getMessageFormatter(schema);
    verify(formatter, never()).parse(any(), any());
  }

  @Test
  void resolvesIdAndPreservesLiteralTopics() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    when(manager.getSchema(schema.getUniqueId())).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(mock(MessageFormatter.class));

    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, schema.getUniqueId(), "/stream//fixed", "feed");
    assertFalse(mapping.isDynamic());
    assertEquals("/stream//fixed", mapping.topicFor(new JsonObject()));
    verify(manager, never()).getSchemaByName(anyString());
  }

  @Test
  void missingAndNonScalarFieldsUseExistingTopicCompilerSemantics() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    when(manager.getSchema("vessel")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(mock(MessageFormatter.class));

    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "vessel", "/ais/{missing}/{object}/{array.0}", "feed");
    assertEquals("/ais/..../..../42", mapping.topicFor(JsonParser.parseString("{\"object\":{},\"array\":[42]}")));
    StreamSchemaMapping illegal = StreamSchemaMapping.resolve(manager, "vessel", "/ais/{id}", "feed");
    assertThrows(IllegalArgumentException.class, () -> illegal.topicFor(JsonParser.parseString("{\"id\":\"a#\"}")));
  }

  @Test
  void strictModeDelegatesValidationAndConversionToFormatter() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    MessageFormatter formatter = mock(MessageFormatter.class);
    when(manager.getSchema("vessel")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(formatter);
    when(manager.getDefaultParseMode()).thenReturn(ParseMode.STRICT);
    byte[] payload = {1};
    when(formatter.parseToJson(payload, ParseMode.STRICT)).thenReturn(new JsonObject());
    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "vessel", "/ais", "feed");

    mapping.decode(payload);
    InOrder order = inOrder(formatter);
    order.verify(formatter).parse(payload, ParseMode.STRICT);
    order.verify(formatter).parseToJson(payload, ParseMode.STRICT);

    byte[] invalid = {2};
    when(formatter.parse(invalid, ParseMode.STRICT)).thenThrow(new ParseException("Invalid payload"));
    assertThrows(ParseException.class, () -> mapping.decode(invalid));
    verify(formatter, never()).parseToJson(invalid, ParseMode.STRICT);
  }

  @Test
  void unknownSchemaAndMissingFormatterFailEstablishment() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    assertThrows(IOException.class, () -> StreamSchemaMapping.resolve(manager, "unknown", "/ais", "feed"));
    when(manager.getSchema("known")).thenReturn(schema());
    assertThrows(IOException.class, () -> StreamSchemaMapping.resolve(manager, "known", "/ais", "feed"));
  }

  @Test
  void extractsArrayInOrderAndMapsEachRecordToItsOwnTopic() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    MessageFormatter formatter = mock(MessageFormatter.class);
    when(manager.getSchema("vessel-report")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(formatter);
    when(manager.getDefaultParseMode()).thenReturn(ParseMode.IGNORE);
    byte[] payload = {1, 2, 3};
    JsonObject decoded = JsonParser.parseString(
        "{\"vessels\":[{\"mmsi\":123,\"name\":\"船\"},{\"mmsi\":456}]}").getAsJsonObject();
    when(formatter.parseToJson(payload, ParseMode.IGNORE)).thenReturn(decoded);
    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "vessel-report", "/ais/{mmsi}", "feed", ".vessels");

    List<String> topics = new ArrayList<>();
    List<String> records = new ArrayList<>();
    for (JsonElement event : mapping.extractEvents(mapping.decode(payload))) {
      topics.add(mapping.topicFor(event));
      records.add(new String(mapping.encodeEvent(event), StandardCharsets.UTF_8));
    }

    assertTrue(mapping.hasEventQuery());
    assertEquals(List.of("/ais/123", "/ais/456"), topics);
    assertEquals(List.of("{\"mmsi\":123,\"name\":\"船\"}", "{\"mmsi\":456}"), records);
    assertEquals(schema.getUniqueId(), mapping.getSchemaId());
    assertEquals(SchemaManager.DEFAULT_JSON_SCHEMA.toString(), mapping.getOutputSchemaId());
    assertArrayEquals(new byte[]{1, 2, 3}, payload);
    verify(formatter).parseToJson(payload, ParseMode.IGNORE);
  }

  @Test
  void extractsSingletonAndHandlesEmptyOrMissingSelection() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    when(manager.getSchema("report")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(mock(MessageFormatter.class));
    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "report", "/fixed", "feed", ".events");

    JsonElement single = mapping.extractEvents(JsonParser.parseString("{\"events\":{\"id\":1}}")).iterator().next();
    assertEquals("/fixed", mapping.topicFor(single));
    assertEquals("{\"id\":1}", new String(mapping.encodeEvent(single), StandardCharsets.UTF_8));
    assertFalse(mapping.extractEvents(JsonParser.parseString("{\"events\":[]}")).iterator().hasNext());
    assertFalse(mapping.extractEvents(JsonParser.parseString("{\"events\":null}")).iterator().hasNext());
    assertFalse(mapping.extractEvents(new JsonObject()).iterator().hasNext());
  }

  @Test
  void rejectsUnsupportedEventShapesAndInvalidQuery() throws IOException {
    SchemaManager manager = mock(SchemaManager.class);
    SchemaConfig schema = schema();
    when(manager.getSchema("report")).thenReturn(schema);
    when(manager.getMessageFormatter(schema)).thenReturn(mock(MessageFormatter.class));
    StreamSchemaMapping mapping = StreamSchemaMapping.resolve(manager, "report", "/events", "feed", ".events");

    assertThrows(IllegalArgumentException.class, () -> mapping.encodeEvent(JsonParser.parseString("42")));
    assertThrows(IllegalArgumentException.class, () -> mapping.encodeEvent(JsonParser.parseString("[]")));
    assertThrows(IOException.class, () -> StreamSchemaMapping.resolve(manager, "report", "/events", "feed", "."));
  }

  private static SchemaConfig schema() {
    SchemaConfig schema = new SchemaConfig();
    schema.setUniqueId(UUID.randomUUID());
    return schema;
  }
}
