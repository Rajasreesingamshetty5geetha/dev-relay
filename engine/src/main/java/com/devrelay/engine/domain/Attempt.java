package com.devrelay.engine.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record Attempt(
        UUID id,
        UUID stepRunId,
        int attemptNo,
        JsonNode request,
        Integer responseStatus,
        String responseBody,
        String error,
        AttemptOutcome outcome,
        Integer durationMs,
        Instant startedAt) {
}
