package com.devrelay.engine.domain;

import java.time.Instant;
import java.util.UUID;

/** A workflow row. {@code webhookSecret} is the encrypted value and must never leave the service layer. */
public record Workflow(
        UUID id,
        String name,
        int currentVersion,
        String webhookSecret,
        Instant createdAt,
        Instant updatedAt) {
}
