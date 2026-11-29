package com.devrelay.engine.domain;

import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;

/** An execution event as carried over Redis pub/sub. */
public record LiveEvent(long id, String type, UUID executionId, UUID workflowId, Instant at, JsonNode data) {

    /** Local marker emitted once a channel subscription is active; never published. */
    public static final LiveEvent READY = new LiveEvent(-1, "ready", null, null, null, null);
}
