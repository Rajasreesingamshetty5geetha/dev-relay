package com.devrelay.engine.domain;

import java.time.Instant;
import java.util.UUID;

/** A step run this instance holds a lease on, with the owning workflow and the database time of the claim. */
public record ClaimedRun(StepRun run, UUID workflowId, Instant claimedAt) {
}
