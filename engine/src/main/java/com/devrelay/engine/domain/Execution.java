package com.devrelay.engine.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record Execution(
        UUID id,
        UUID workflowId,
        int version,
        String triggerKey,
        JsonNode input,
        ExecutionStatus status,
        String currentStep,
        String error,
        Instant startedAt,
        Instant finishedAt) {
}
