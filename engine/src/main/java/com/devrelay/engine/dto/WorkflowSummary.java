package com.devrelay.engine.dto;

import java.time.Instant;
import java.util.UUID;

public record WorkflowSummary(
        UUID id,
        String name,
        int version,
        String webhookUrl,
        long executionsToday,
        String lastStatus,
        Instant createdAt,
        Instant updatedAt) {
}
