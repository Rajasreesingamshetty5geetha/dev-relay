package com.devrelay.engine.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

public record ExecutionEvent(long id, UUID executionId, String type, JsonNode payload, Instant at) {

    public static final String EXECUTION_UPDATED = "execution.updated";
    public static final String STEP_UPDATED = "step.updated";
    public static final String ATTEMPT_RECORDED = "attempt.recorded";
    public static final String HEARTBEAT = "heartbeat";
}
