package com.devrelay.engine.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;

public record VersionView(int version, JsonNode definition, Instant createdAt) {
}
