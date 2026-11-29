package com.devrelay.engine.repository;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.r2dbc.postgresql.codec.Json;
import io.r2dbc.spi.Row;
import org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec;

/** Small helpers shared by the repositories. */
final class Sql {

    private Sql() {
    }

    static GenericExecuteSpec bind(GenericExecuteSpec spec, String name, Object value, Class<?> type) {
        return value == null ? spec.bindNull(name, type) : spec.bind(name, value);
    }

    static GenericExecuteSpec bindJson(GenericExecuteSpec spec, String name, JsonNode value) {
        return value == null ? spec.bindNull(name, Json.class) : spec.bind(name, Json.of(value.toString()));
    }

    static JsonNode json(ObjectMapper mapper, Row row, String column) {
        Json value = row.get(column, Json.class);
        if (value == null) {
            return null;
        }
        try {
            return mapper.readTree(value.asString());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Column " + column + " holds invalid JSON", e);
        }
    }

    static int intValue(Row row, String column) {
        Integer value = row.get(column, Integer.class);
        return value == null ? 0 : value;
    }
}
