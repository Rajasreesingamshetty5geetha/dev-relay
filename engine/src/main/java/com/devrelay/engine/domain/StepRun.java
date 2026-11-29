package com.devrelay.engine.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record StepRun(
        UUID id,
        UUID executionId,
        String stepId,
        int stepIndex,
        StepKind kind,
        StepStatus status,
        int attempt,
        Instant nextRunAt,
        Instant lockedUntil,
        String lockedBy,
        JsonNode output,
        Instant createdAt,
        Instant updatedAt) {
}
