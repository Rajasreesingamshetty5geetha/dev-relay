package com.devrelay.engine.executor;

import com.fasterxml.jackson.databind.JsonNode;

/**
 * What to do with a step run after an attempt.
 *
 * @param delaySeconds  for RETRY, how long until the run is due again
 * @param refundAttempt for RETRY, whether the attempt should not count against maxAttempts
 * @param output        the response to store on the run (status and body), if any
 */
public record Decision(Type type, Double delaySeconds, boolean refundAttempt, String error, JsonNode output) {

    public enum Type {
        SUCCEED,
        RETRY,
        FAIL
    }

    public static Decision succeed(JsonNode output) {
        return new Decision(Type.SUCCEED, null, false, null, output);
    }

    public static Decision retry(long delayMs, boolean refundAttempt, String error) {
        return new Decision(Type.RETRY, Math.max(0, delayMs) / 1000.0, refundAttempt, error, null);
    }

    public static Decision fail(String error, JsonNode output) {
        return new Decision(Type.FAIL, null, false, error, output);
    }
}
