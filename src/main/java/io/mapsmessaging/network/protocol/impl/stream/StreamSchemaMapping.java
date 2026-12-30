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
import io.mapsmessaging.api.transformers.TopicNameCompiler;
import io.mapsmessaging.engine.schema.SchemaManager;
import io.mapsmessaging.jsonquery.JsonQueryCompiler;
import io.mapsmessaging.jsonquery.JsonQueryParser;
import io.mapsmessaging.jsonquery.parser.JsonQueryParseException;
import io.mapsmessaging.schemas.config.SchemaConfig;
import io.mapsmessaging.schemas.formatters.MessageFormatter;
import io.mapsmessaging.schemas.formatters.ParseMode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/** Uses an existing registered schema and topic compiler for one stream connection. */
final class StreamSchemaMapping {

  private final SchemaManager manager;
  private final String schemaId;
  private final MessageFormatter formatter;
  private final String topic;
  private final String source;
  private final boolean dynamic;
  private final Function<JsonElement, JsonElement> eventProgram;
  private final Map<String, Function<JsonElement, JsonElement>> queries = new LinkedHashMap<>();

  static StreamSchemaMapping resolve(SchemaManager manager, String name, String topic, String source) throws IOException {
    return resolve(manager, name, topic, source, "");
  }

  static StreamSchemaMapping resolve(SchemaManager manager, String name, String topic, String source, String eventQuery) throws IOException {
    SchemaConfig schema = manager.getSchema(name);
    if (schema == null) {
      schema = manager.getSchemaByName(name);
    }
    if (schema == null || schema.getUniqueId() == null || schema.getUniqueId().isBlank()) {
      throw new IOException("Unknown stream schema " + name);
    }
    MessageFormatter formatter = manager.getMessageFormatter(schema);
    if (formatter == null) {
      throw new IOException("No formatter for stream schema " + name);
    }
    try {
      return new StreamSchemaMapping(manager, schema.getUniqueId(), formatter, topic, source, eventQuery);
    } catch (IllegalArgumentException failure) {
      throw new IOException("Invalid stream topic template or eventQuery", failure);
    }
  }

  private StreamSchemaMapping(SchemaManager manager, String schemaId, MessageFormatter formatter, String topic, String source, String eventQuery) {
    this.manager = manager;
    this.schemaId = schemaId;
    this.formatter = formatter;
    this.topic = topic;
    this.source = source;
    dynamic = topic.contains("{");
    boolean extract = eventQuery != null && !eventQuery.isBlank();
    JsonQueryCompiler compiler = dynamic || extract ? JsonQueryCompiler.createDefault() : null;
    eventProgram = extract ? compileEventQuery(compiler, eventQuery) : null;
    if (dynamic) {
      // Let the existing template compiler identify its placeholders. Compile each
      // field expression once, before processing any incoming payloads.
      TopicNameCompiler.computeTopicName(topic, source, key -> {
        queries.computeIfAbsent(key, path -> compilePath(compiler, path));
        return "value";
      });
    }
  }

  private static Function<JsonElement, JsonElement> compilePath(JsonQueryCompiler compiler, String path) {
    try {
      return compiler.compile(JsonQueryParser.parse(path.startsWith(".") ? path : "." + path));
    } catch (JsonQueryParseException failure) {
      throw new IllegalArgumentException("Invalid topic field " + path, failure);
    }
  }

  private static Function<JsonElement, JsonElement> compileEventQuery(JsonQueryCompiler compiler, String query) {
    try {
      return compiler.compile(JsonQueryParser.parse(query));
    } catch (JsonQueryParseException failure) {
      throw new IllegalArgumentException("Invalid eventQuery", failure);
    }
  }

  boolean hasEventQuery() {
    return eventProgram != null;
  }

  Iterable<JsonElement> extractEvents(JsonElement json) {
    JsonElement result = eventProgram.apply(json);
    if (result == null || result.isJsonNull()) {
      return List.of();
    }
    return result.isJsonArray() ? result.getAsJsonArray() : List.of(result);
  }

  byte[] encodeEvent(JsonElement event) {
    if (event == null || !event.isJsonObject()) {
      throw new IllegalArgumentException("Stream eventQuery must select JSON object records");
    }
    return event.toString().getBytes(StandardCharsets.UTF_8);
  }

  String getOutputSchemaId() {
    return hasEventQuery() ? SchemaManager.DEFAULT_JSON_SCHEMA.toString() : schemaId;
  }

  JsonElement decode(byte[] payload) throws IOException {
    ParseMode mode = manager.getDefaultParseMode();
    if (mode == ParseMode.STRICT) {
      // The JSON formatter validates in parse(), not parseToJson().
      formatter.parse(payload, mode);
    }
    JsonElement json = formatter.parseToJson(payload, mode);
    if (json == null || json.isJsonNull()) {
      throw new IOException("Stream formatter returned no JSON");
    }
    return json;
  }

  String topicFor(JsonElement json) {
    if (!dynamic) {
      return topic;
    }
    return TopicNameCompiler.computeTopicName(topic, source, key -> {
      JsonElement value = queries.get(key).apply(json);
      return value != null && value.isJsonPrimitive() ? value.getAsString() : null;
    });
  }

  boolean isDynamic() {
    return dynamic;
  }

  String getSchemaId() {
    return schemaId;
  }
}
