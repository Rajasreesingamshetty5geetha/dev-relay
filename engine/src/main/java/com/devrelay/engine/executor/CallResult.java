package com.devrelay.engine.executor;

import java.time.Instant;

/** What happened on the wire for one outbound call. Exactly one of {@code status} and {@code failure} is set. */
public record CallResult(Integer status, String body, String retryAfter, Failure failure, String message,
                         Instant retryAt) {

    public enum Failure {
        /** No response within the step timeout; the request may have been processed. */
        TIMEOUT,
        /** The connection could not be established; the request was never sent. */
        CONNECT,
        /** The connection dropped after the request was written; outcome unknown. */
        CLOSED_AFTER_SEND,
        RESPONSE_TOO_LARGE,
        OTHER,
        /** The host circuit breaker rejected the call; nothing was sent. */
        CIRCUIT_OPEN,
        /** The host bulkhead is full; nothing was sent. */
        BULKHEAD_FULL
    }

    public static CallResult response(int status, String body, String retryAfter) {
        return new CallResult(status, body, retryAfter, null, null, null);
    }

    public static CallResult failure(Failure failure, String message) {
        return new CallResult(null, null, null, failure, message, null);
    }

    public static CallResult circuitOpen(Instant retryAt) {
        return new CallResult(null, null, null, Failure.CIRCUIT_OPEN, "CIRCUIT_OPEN", retryAt);
    }

    public static CallResult bulkheadFull() {
        return new CallResult(null, null, null, Failure.BULKHEAD_FULL, "BULKHEAD_FULL", null);
    }

    /** Whether the target host should be blamed for this result (feeds the circuit breaker). */
    public boolean countsAsHostFailure() {
        if (status != null) {
            return status >= 500;
        }
        return failure == Failure.TIMEOUT || failure == Failure.CONNECT || failure == Failure.CLOSED_AFTER_SEND
                || failure == Failure.OTHER;
    }

    public boolean notSent() {
        return failure == Failure.CIRCUIT_OPEN || failure == Failure.BULKHEAD_FULL;
    }
}
