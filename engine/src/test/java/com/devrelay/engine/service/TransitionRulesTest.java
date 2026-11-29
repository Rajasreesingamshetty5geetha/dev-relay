package com.devrelay.engine.service;

import static com.devrelay.engine.domain.ExecutionStatus.CANCELLED;
import static com.devrelay.engine.domain.ExecutionStatus.COMPENSATING;
import static com.devrelay.engine.domain.ExecutionStatus.FAILED;
import static com.devrelay.engine.domain.ExecutionStatus.NEEDS_ATTENTION;
import static com.devrelay.engine.domain.ExecutionStatus.PENDING;
import static com.devrelay.engine.domain.ExecutionStatus.RUNNING;
import static com.devrelay.engine.domain.ExecutionStatus.SUCCEEDED;
import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.domain.StepKind;
import com.devrelay.engine.domain.StepRun;
import com.devrelay.engine.domain.StepStatus;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.domain.WorkflowDefinition.Step;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TransitionRulesTest {

    @Test
    void executionHappyPathAndCompensationTransitionsAreLegal() {
        assertThat(PENDING.canMoveTo(RUNNING)).isTrue();
        assertThat(RUNNING.canMoveTo(SUCCEEDED)).isTrue();
        assertThat(RUNNING.canMoveTo(COMPENSATING)).isTrue();
        assertThat(RUNNING.canMoveTo(FAILED)).isTrue();
        assertThat(COMPENSATING.canMoveTo(FAILED)).isTrue();
        assertThat(COMPENSATING.canMoveTo(NEEDS_ATTENTION)).isTrue();
        assertThat(COMPENSATING.canMoveTo(CANCELLED)).isTrue();
    }

    @Test
    void replayAndCancelTransitions() {
        assertThat(FAILED.canMoveTo(RUNNING)).isTrue();
        assertThat(NEEDS_ATTENTION.canMoveTo(RUNNING)).isTrue();
        assertThat(PENDING.canMoveTo(CANCELLED)).isTrue();
        assertThat(RUNNING.canMoveTo(CANCELLED)).isTrue();
        assertThat(NEEDS_ATTENTION.canMoveTo(CANCELLED)).isTrue();
        assertThat(NEEDS_ATTENTION.canMoveTo(COMPENSATING)).isTrue();
    }

    @Test
    void illegalExecutionTransitionsAreRejected() {
        assertThat(SUCCEEDED.canMoveTo(RUNNING)).isFalse();
        assertThat(SUCCEEDED.canMoveTo(FAILED)).isFalse();
        assertThat(CANCELLED.canMoveTo(RUNNING)).isFalse();
        assertThat(PENDING.canMoveTo(SUCCEEDED)).isFalse();
        assertThat(PENDING.canMoveTo(COMPENSATING)).isFalse();
        assertThat(FAILED.canMoveTo(SUCCEEDED)).isFalse();
        assertThat(COMPENSATING.canMoveTo(SUCCEEDED)).isFalse();
        assertThat(COMPENSATING.canMoveTo(RUNNING)).isFalse();
    }

    @Test
    void terminalExecutionStatusesAllowNothingButThemselves() {
        for (ExecutionStatus to : ExecutionStatus.values()) {
            assertThat(SUCCEEDED.canMoveTo(to)).isEqualTo(to == SUCCEEDED);
            assertThat(CANCELLED.canMoveTo(to)).isEqualTo(to == CANCELLED);
        }
    }

    @Test
    void stepTransitions() {
        assertThat(StepStatus.WAITING.canMoveTo(StepStatus.RUNNING)).isTrue();
        assertThat(StepStatus.RUNNING.canMoveTo(StepStatus.SUCCEEDED)).isTrue();
        assertThat(StepStatus.RUNNING.canMoveTo(StepStatus.RETRY_SCHEDULED)).isTrue();
        assertThat(StepStatus.RUNNING.canMoveTo(StepStatus.FAILED)).isTrue();
        assertThat(StepStatus.RETRY_SCHEDULED.canMoveTo(StepStatus.RUNNING)).isTrue();
        assertThat(StepStatus.WAITING.canMoveTo(StepStatus.SKIPPED)).isTrue();

        assertThat(StepStatus.WAITING.canMoveTo(StepStatus.SUCCEEDED)).isFalse();
        assertThat(StepStatus.RETRY_SCHEDULED.canMoveTo(StepStatus.SUCCEEDED)).isFalse();
        assertThat(StepStatus.SUCCEEDED.canMoveTo(StepStatus.RUNNING)).isFalse();
        assertThat(StepStatus.FAILED.canMoveTo(StepStatus.RETRY_SCHEDULED)).isFalse();
        assertThat(StepStatus.SKIPPED.canMoveTo(StepStatus.WAITING)).isFalse();
    }

    // ------------------------------------------------------------ replay resume point

    private static WorkflowDefinition definition(boolean secondCritical) {
        Step a = new Step("a", "POST", "http://h/a", null, null, null, null, null, null, null, null);
        Step b = new Step("b", "POST", "http://h/b", null, null, null, null, null, null, secondCritical, null);
        Step c = new Step("c", "POST", "http://h/c", null, null, null, null, null, null, null, null);
        return new WorkflowDefinition("wf", null, List.of(a, b, c)).withDefaults();
    }

    private static StepRun run(int index, StepStatus status) {
        Instant now = Instant.now();
        return new StepRun(UUID.randomUUID(), UUID.randomUUID(), "s" + index, index, StepKind.FORWARD, status, 1,
                null, null, null, null, now, now);
    }

    @Test
    void replayResumesAtTheFirstUnfinishedCriticalStep() {
        Map<Integer, StepRun> latest = new HashMap<>();
        latest.put(0, run(0, StepStatus.SUCCEEDED));
        latest.put(1, run(1, StepStatus.FAILED));
        latest.put(2, run(2, StepStatus.SKIPPED));
        assertThat(ExecutionStateService.resumeIndex(definition(true), latest)).isEqualTo(1);
    }

    @Test
    void replaySkipsPastToleratedNonCriticalFailures() {
        Map<Integer, StepRun> latest = new HashMap<>();
        latest.put(0, run(0, StepStatus.SUCCEEDED));
        latest.put(1, run(1, StepStatus.FAILED));
        latest.put(2, run(2, StepStatus.FAILED));
        assertThat(ExecutionStateService.resumeIndex(definition(false), latest)).isEqualTo(2);
    }

    @Test
    void nothingToReplayWhenEveryStepSucceeded() {
        Map<Integer, StepRun> latest = new HashMap<>();
        for (int i = 0; i < 3; i++) {
            latest.put(i, run(i, StepStatus.SUCCEEDED));
        }
        assertThat(ExecutionStateService.resumeIndex(definition(true), latest)).isEqualTo(-1);
    }
}
