package com.devrelay.engine.dto;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record WorkflowView(
        UUID id,
        String name,
        int version,
        JsonNode definition,
        String webhookUrl,
        Instant createdAt,
        Instant updatedAt) {
}
