package com.devrelay.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.WorkflowDefinition.Backoff;
import com.devrelay.engine.domain.WorkflowDefinition.CallSpec;
import com.devrelay.engine.domain.WorkflowDefinition.Retry;
import com.devrelay.engine.executor.CallResult.Failure;
import com.devrelay.engine.executor.OutcomeRules.Classification;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class OutcomeRulesTest {

    private static final Retry EXP = new Retry(4, Backoff.EXPONENTIAL, 1000L, 5000L, false);

    private static CallSpec call(List<Integer> expect, boolean safeToRetry) {
        return new CallSpec("POST", "http://h/x", Map.of(), null, 1000, expect, EXP, safeToRetry);
    }

    // ------------------------------------------------------------ backoff

    @Test
    void exponentialBackoffDoublesAndIsCapped() {
        assertThat(OutcomeRules.backoffMs(EXP, 1, 0.5)).isEqualTo(1000);
        assertThat(OutcomeRules.backoffMs(EXP, 2, 0.5)).isEqualTo(2000);
        assertThat(OutcomeRules.backoffMs(EXP, 3, 0.5)).isEqualTo(4000);
        assertThat(OutcomeRules.backoffMs(EXP, 4, 0.5)).isEqualTo(5000);
        assertThat(OutcomeRules.backoffMs(EXP, 30, 0.5)).isEqualTo(5000);
    }

    @Test
    void fixedBackoffStaysAtInitial() {
        Retry fixed = new Retry(3, Backoff.FIXED, 700L, 5000L, false);
        assertThat(OutcomeRules.backoffMs(fixed, 1, 0.1)).isEqualTo(700);
        assertThat(OutcomeRules.backoffMs(fixed, 5, 0.9)).isEqualTo(700);
    }

    @Test
    void jitterStaysWithinTwentyPercent() {
        Retry jittered = new Retry(4, Backoff.EXPONENTIAL, 1000L, 30000L, true);
        assertThat(OutcomeRules.backoffMs(jittered, 2, 0.0)).isEqualTo(1600);
        assertThat(OutcomeRules.backoffMs(jittered, 2, 0.5)).isEqualTo(2000);
        assertThat(OutcomeRules.backoffMs(jittered, 2, 0.999999)).isEqualTo(2400);
        for (int i = 0; i < 1000; i++) {
            long d = OutcomeRules.backoffMs(jittered, 3, Math.random());
            assertThat(d).isBetween(3200L, 4800L);
        }
    }

    // ------------------------------------------------------------ classification

    @Test
    void expectedStatusIsSuccess() {
        assertThat(OutcomeRules.classify(CallResult.response(201, "{}", null), call(List.of(200, 201), true)).outcome())
                .isEqualTo(AttemptOutcome.SUCCESS);
        assertThat(OutcomeRules.classify(CallResult.response(204, "", null), call(null, true)).outcome())
                .isEqualTo(AttemptOutcome.SUCCESS);
    }

    @Test
    void unexpectedTwoHundredAndFourHundredsAreFinal() {
        assertThat(OutcomeRules.classify(CallResult.response(202, "", null), call(List.of(200), true)).outcome())
                .isEqualTo(AttemptOutcome.FINAL);
        assertThat(OutcomeRules.classify(CallResult.response(404, "", null), call(null, true)).outcome())
                .isEqualTo(AttemptOutcome.FINAL);
        assertThat(OutcomeRules.classify(CallResult.response(409, "", null), call(null, true)).outcome())
                .isEqualTo(AttemptOutcome.FINAL);
    }

    @Test
    void serverErrorsAndRateLimitsAreRetryable() {
        assertThat(OutcomeRules.classify(CallResult.response(503, "", null), call(null, true)).outcome())
                .isEqualTo(AttemptOutcome.RETRYABLE);
        Classification limited = OutcomeRules.classify(CallResult.response(429, "", "2"), call(null, true));
        assertThat(limited.outcome()).isEqualTo(AttemptOutcome.RETRYABLE);
        assertThat(limited.retryAfterMs()).isEqualTo(2000L);
        assertThat(OutcomeRules.classify(CallResult.response(429, "", null), call(null, true)).retryAfterMs()).isNull();
    }

    @Test
    void timeoutDependsOnSafeToRetry() {
        CallResult timeout = CallResult.failure(Failure.TIMEOUT, "Timed out");
        assertThat(OutcomeRules.classify(timeout, call(null, true)).outcome()).isEqualTo(AttemptOutcome.RETRYABLE);
        assertThat(OutcomeRules.classify(timeout, call(null, false)).outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
        CallResult closed = CallResult.failure(Failure.CLOSED_AFTER_SEND, "closed");
        assertThat(OutcomeRules.classify(closed, call(null, false)).outcome()).isEqualTo(AttemptOutcome.UNKNOWN);
    }

    @Test
    void connectionFailuresAreRetryableEvenWhenNotSafeToRetry() {
        CallResult refused = CallResult.failure(Failure.CONNECT, "refused");
        assertThat(OutcomeRules.classify(refused, call(null, false)).outcome()).isEqualTo(AttemptOutcome.RETRYABLE);
        CallResult tooLarge = CallResult.failure(Failure.RESPONSE_TOO_LARGE, "big");
        assertThat(OutcomeRules.classify(tooLarge, call(null, true)).outcome()).isEqualTo(AttemptOutcome.FINAL);
    }

    @Test
    void retryAfterParsing() {
        assertThat(OutcomeRules.retryAfterMs("3")).isEqualTo(3000L);
        assertThat(OutcomeRules.retryAfterMs(" 0 ")).isEqualTo(0L);
        assertThat(OutcomeRules.retryAfterMs("Wed, 21 Oct 2015 07:28:00 GMT")).isNull();
        assertThat(OutcomeRules.retryAfterMs("-1")).isNull();
    }

    // ------------------------------------------------------------ decisions

    @Test
    void retryableWithAttemptsLeftIsRescheduled() {
        Classification c = new Classification(AttemptOutcome.RETRYABLE, "HTTP 500", null);
        Decision d = OutcomeRules.decide(c, 2, call(null, true), null, 0.5);
        assertThat(d.type()).isEqualTo(Decision.Type.RETRY);
        assertThat(d.delaySeconds()).isEqualTo(2.0);
        assertThat(d.refundAttempt()).isFalse();
    }

    @Test
    void retryAfterOverridesBackoff() {
        Classification c = new Classification(AttemptOutcome.RETRYABLE, "HTTP 429", 7000L);
        assertThat(OutcomeRules.decide(c, 1, call(null, true), null, 0.5).delaySeconds()).isEqualTo(7.0);
    }

    @Test
    void retryableOnLastAttemptFails() {
        Classification c = new Classification(AttemptOutcome.RETRYABLE, "HTTP 500", null);
        Decision d = OutcomeRules.decide(c, 4, call(null, true), null, 0.5);
        assertThat(d.type()).isEqualTo(Decision.Type.FAIL);
        assertThat(d.error()).contains("4 attempts");
    }

    @Test
    void finalAndUnknownFailImmediately() {
        assertThat(OutcomeRules.decide(new Classification(AttemptOutcome.FINAL, "HTTP 400", null), 1, call(null, true), null, 0.5)
                .type()).isEqualTo(Decision.Type.FAIL);
        assertThat(OutcomeRules.decide(new Classification(AttemptOutcome.UNKNOWN, "timeout", null), 1, call(null, false), null, 0.5)
                .type()).isEqualTo(Decision.Type.FAIL);
    }

    @Test
    void hostFailureAccounting() {
        assertThat(CallResult.response(500, "", null).countsAsHostFailure()).isTrue();
        assertThat(CallResult.response(404, "", null).countsAsHostFailure()).isFalse();
        assertThat(CallResult.response(429, "", null).countsAsHostFailure()).isFalse();
        assertThat(CallResult.failure(Failure.TIMEOUT, "t").countsAsHostFailure()).isTrue();
        assertThat(CallResult.failure(Failure.RESPONSE_TOO_LARGE, "t").countsAsHostFailure()).isFalse();
    }
}
