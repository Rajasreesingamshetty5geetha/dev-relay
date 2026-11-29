package com.devrelay.engine.executor;

import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.WorkflowDefinition.Backoff;
import com.devrelay.engine.domain.WorkflowDefinition.CallSpec;
import com.devrelay.engine.domain.WorkflowDefinition.Retry;
import com.fasterxml.jackson.databind.JsonNode;

/** Pure rules: how a call result is classified, and how long to wait before the next attempt. */
public final class OutcomeRules {

    /** Classification of one attempt. {@code retryAfterMs} is set when the server asked for a specific delay. */
    public record Classification(AttemptOutcome outcome, String error, Long retryAfterMs) {
    }

    private OutcomeRules() {
    }

    public static Classification classify(CallResult result, CallSpec call) {
        if (result.status() != null) {
            int status = result.status();
            if (call.accepts(status)) {
                return new Classification(AttemptOutcome.SUCCESS, null, null);
            }
            if (status == 429) {
                return new Classification(AttemptOutcome.RETRYABLE, "HTTP 429", retryAfterMs(result.retryAfter()));
            }
            if (status >= 500) {
                return new Classification(AttemptOutcome.RETRYABLE, "HTTP " + status, null);
            }
            return new Classification(AttemptOutcome.FINAL, "HTTP " + status, null);
        }
        String message = result.message() == null ? result.failure().name() : result.message();
        return switch (result.failure()) {
            case TIMEOUT, CLOSED_AFTER_SEND -> call.safeToRetry()
                    ? new Classification(AttemptOutcome.RETRYABLE, message, null)
                    : new Classification(AttemptOutcome.UNKNOWN, message + " (not safe to retry)", null);
            case RESPONSE_TOO_LARGE -> new Classification(AttemptOutcome.FINAL, message, null);
            case CONNECT, OTHER, CIRCUIT_OPEN, BULKHEAD_FULL -> new Classification(AttemptOutcome.RETRYABLE, message, null);
        };
    }

    /**
     * Delay before attempt {@code failedAttempt + 1}. EXPONENTIAL: min(maxMs, initialMs * 2^(n-1)); FIXED:
     * min(maxMs, initialMs). Jitter spreads the result by plus or minus 20 percent using {@code random} in [0, 1).
     */
    public static long backoffMs(Retry retry, int failedAttempt, double random) {
        int n = Math.max(1, failedAttempt);
        double base = retry.backoff() == Backoff.FIXED
                ? retry.initialMs()
                : retry.initialMs() * Math.pow(2, n - 1);
        double delay = Math.min(retry.maxMs(), base);
        if (Boolean.TRUE.equals(retry.jitter())) {
            delay = delay * (0.8 + 0.4 * random);
        }
        return Math.max(0L, Math.round(delay));
    }

    /** Parses Retry-After given in seconds; other forms are ignored. */
    public static Long retryAfterMs(String header) {
        if (header == null || header.isBlank()) {
            return null;
        }
        try {
            long seconds = Long.parseLong(header.trim());
            return seconds < 0 ? null : seconds * 1000L;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    /** Turns a classification into the next state of the step run. */
    public static Decision decide(Classification c, int attemptNo, CallSpec call, JsonNode output, double random) {
        return switch (c.outcome()) {
            case SUCCESS -> Decision.succeed(output);
            case RETRYABLE -> {
                if (attemptNo < call.retry().maxAttempts()) {
                    long delay = c.retryAfterMs() != null ? c.retryAfterMs() : backoffMs(call.retry(), attemptNo, random);
                    yield Decision.retry(delay, false, c.error());
                }
                yield Decision.fail(c.error() + " (gave up after " + attemptNo + " attempts)", output);
            }
            case FINAL, UNKNOWN -> Decision.fail(c.error(), output);
        };
    }
}
