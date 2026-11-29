package com.devrelay.engine.service;

import com.devrelay.engine.domain.Attempt;
import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.ClaimedRun;
import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionEvent;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.domain.LiveEvent;
import com.devrelay.engine.domain.StepKind;
import com.devrelay.engine.domain.StepRun;
import com.devrelay.engine.domain.StepStatus;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.domain.WorkflowDefinition.Step;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.exception.IllegalTransitionException;
import com.devrelay.engine.executor.Decision;
import com.devrelay.engine.repository.ExecutionRepository;
import com.devrelay.engine.repository.ExecutionRepository.NewEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.TransientDataAccessException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.util.retry.Retry;

/**
 * The only place that changes execution and step-run state. Every change is checked against the transition
 * rules, recorded in execution_events within the same transaction, and published to Redis after commit.
 * Each transaction first locks the execution row, so changes to one execution never interleave.
 */
@Service
public class ExecutionStateService {

    private static final Logger log = LoggerFactory.getLogger(ExecutionStateService.class);

    public static final String CANCELLED_BY_REQUEST = "Cancelled by request";

    /** Outcome of webhook intake. */
    public record Created(Execution execution, boolean duplicate) {
    }

    /** Events and metric updates collected inside one transaction, applied after it commits. */
    private static final class Changes {
        final List<LiveEvent> events = Collections.synchronizedList(new ArrayList<>());
        final List<ExecutionStatus> statuses = Collections.synchronizedList(new ArrayList<>());
    }

    private final ExecutionRepository repo;
    private final WorkflowService workflows;
    private final TransactionalOperator tx;
    private final LiveEventHub hub;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public ExecutionStateService(ExecutionRepository repo, WorkflowService workflows, TransactionalOperator tx,
                                 LiveEventHub hub, ObjectMapper mapper, MeterRegistry meters) {
        this.repo = repo;
        this.workflows = workflows;
        this.tx = tx;
        this.hub = hub;
        this.mapper = mapper;
        this.meters = meters;
    }

    // ================================================================ public operations

    public Mono<Created> createExecution(UUID workflowId, int version, WorkflowDefinition def, String triggerKey,
                                         JsonNode input) {
        List<String> ids = def.steps().stream().map(Step::id).toList();
        List<Integer> indexes = new ArrayList<>();
        for (int i = 0; i < ids.size(); i++) {
            indexes.add(i);
        }
        return inTx(ch -> optional(repo.insertIfAbsent(workflowId, version, triggerKey, input, ids.get(0)))
                .flatMap(inserted -> {
                    if (inserted.isEmpty()) {
                        return repo.findByTriggerKey(workflowId, triggerKey).map(e -> new Created(e, true));
                    }
                    Execution e = inserted.get();
                    ch.statuses.add(ExecutionStatus.PENDING);
                    return repo.insertRuns(e.id(), StepKind.FORWARD, ids, indexes, 0)
                            .then(event(ch, e, ExecutionEvent.EXECUTION_UPDATED, e))
                            .doOnSuccess(v -> log.info("Execution {} created for workflow {} (step {})",
                                    e.id(), workflowId, ids.get(0)))
                            .thenReturn(new Created(e, false));
                }));
    }

    /** Claims up to {@code limit} due runs for {@code owner} and records a step.updated event for each. */
    public Flux<ClaimedRun> claimDue(int limit, String owner, Duration lease) {
        return inTx(ch -> repo.claimDue(limit, owner, lease.toMillis() / 1000.0).collectList()
                .flatMap(claimed -> stepEvents(ch, claimed).thenReturn(claimed)))
                .flatMapMany(Flux::fromIterable);
    }

    /** Puts RUNNING rows whose lease expired back to RETRY_SCHEDULED, recording an UNKNOWN attempt for each. */
    public Mono<Integer> releaseExpiredLeases() {
        return inTx(ch -> repo.releaseExpired(100).collectList().flatMap(released -> Flux.fromIterable(released)
                .concatMap(c -> {
                    StepRun run = c.run();
                    log.warn("Lease expired for execution {} step {} (attempt {}); rescheduling",
                            run.executionId(), run.stepId(), run.attempt());
                    Attempt unknown = new Attempt(null, run.id(), run.attempt(), null, null, null,
                            "LEASE_EXPIRED", AttemptOutcome.UNKNOWN, null, null);
                    return repo.insertAttempt(unknown)
                            .flatMap(a -> event(ch, run.executionId(), c.workflowId(), ExecutionEvent.ATTEMPT_RECORDED, a))
                            .then(event(ch, run.executionId(), c.workflowId(), ExecutionEvent.STEP_UPDATED, run));
                })
                .then(Mono.just(released.size()))))
                .doOnNext(n -> {
                    if (n > 0) {
                        meters.counter("devrelay.attempts", "outcome", AttemptOutcome.UNKNOWN.name()).increment(n);
                    }
                })
                .defaultIfEmpty(0);
    }

    /** Moves a PENDING execution to RUNNING when its first step starts; returns the current execution. */
    public Mono<Execution> startExecution(UUID executionId) {
        return inTx(ch -> repo.lock(executionId).flatMap(exec -> exec.status() == ExecutionStatus.PENDING
                ? moveExecution(ch, exec, ExecutionStatus.RUNNING, exec.currentStep(), null, false)
                : Mono.just(exec)));
    }

    /** Releases a claimed run that must not execute (its execution moved on). */
    public Mono<Void> skipClaimed(ClaimedRun claimed, WorkflowDefinition def) {
        StepRun run = claimed.run();
        return inTx(ch -> repo.lock(run.executionId()).flatMap(exec ->
                finishRun(ch, exec, run, StepStatus.SKIPPED, null, null, -1)
                        .flatMap(updated -> exec.status() == ExecutionStatus.COMPENSATING
                                ? continueCompensation(ch, exec)
                                : Mono.<Void>empty())
                        .thenReturn(Boolean.TRUE)))
                .onErrorResume(LeaseLost.class, e -> Mono.empty())
                .then();
    }

    /** Applies the result of an attempt: stores the attempt and moves the step and execution on. */
    public Mono<Void> recordOutcome(ClaimedRun claimed, WorkflowDefinition def, Attempt attempt, Decision decision) {
        StepRun run = claimed.run();
        StepStatus target = switch (decision.type()) {
            case SUCCEED -> StepStatus.SUCCEEDED;
            case RETRY -> StepStatus.RETRY_SCHEDULED;
            case FAIL -> StepStatus.FAILED;
        };
        return inTx(ch -> repo.lock(run.executionId()).flatMap(exec ->
                finishRun(ch, exec, run, target, decision.output(), decision.delaySeconds(),
                        decision.refundAttempt() ? -1 : 0)
                        .flatMap(updated -> {
                            Mono<Void> stored = attempt == null
                                    ? Mono.empty()
                                    : repo.insertAttempt(attempt)
                                    .flatMap(a -> event(ch, exec, ExecutionEvent.ATTEMPT_RECORDED, a));
                            return stored.then(Mono.defer(() -> afterStep(ch, exec, def, updated, decision)));
                        })
                        .thenReturn(Boolean.TRUE)))
                .onErrorResume(LeaseLost.class, e -> {
                    log.warn("Execution {} step {}: lease lost before the outcome was stored; result discarded",
                            run.executionId(), run.stepId());
                    return Mono.empty();
                })
                .then();
    }

    /** Restarts a FAILED or NEEDS_ATTENTION execution at its failed step, keeping completed outputs. */
    public Mono<Execution> replay(UUID executionId) {
        return inTx(ch -> repo.lock(executionId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Execution " + executionId + " not found")))
                .flatMap(exec -> {
                    if (exec.status() != ExecutionStatus.FAILED && exec.status() != ExecutionStatus.NEEDS_ATTENTION) {
                        return Mono.error(notReplayable("Only FAILED or NEEDS_ATTENTION executions can be replayed"));
                    }
                    return workflows.definition(exec.workflowId(), exec.version())
                            .flatMap(def -> repo.runsForExecution(executionId).collectList()
                                    .flatMap(runs -> replay(ch, exec, def, runs)));
                }));
    }

    /** Cancels pending work; with {@code compensate}, undoes completed steps first. */
    public Mono<Execution> cancel(UUID executionId, boolean compensate) {
        return inTx(ch -> repo.lock(executionId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Execution " + executionId + " not found")))
                .flatMap(exec -> {
                    ExecutionStatus s = exec.status();
                    if (s != ExecutionStatus.PENDING && s != ExecutionStatus.RUNNING && s != ExecutionStatus.NEEDS_ATTENTION) {
                        return Mono.error(ApiException.conflict("NOT_CANCELLABLE",
                                "Execution is " + s + " and cannot be cancelled"));
                    }
                    log.info("Execution {} cancel requested (compensate={})", exec.id(), compensate);
                    Mono<Void> work = skipPending(ch, exec, null).then(Mono.defer(() -> {
                        if (!compensate || s == ExecutionStatus.PENDING) {
                            return moveExecution(ch, exec, ExecutionStatus.CANCELLED, null, CANCELLED_BY_REQUEST, true).then();
                        }
                        return workflows.definition(exec.workflowId(), exec.version())
                                .flatMap(def -> beginCompensation(ch, exec, def, CANCELLED_BY_REQUEST,
                                        ExecutionStatus.CANCELLED));
                    }));
                    return work.then(repo.find(executionId));
                }));
    }

    // ================================================================ transitions

    private Mono<Void> afterStep(Changes ch, Execution exec, WorkflowDefinition def, StepRun run, Decision decision) {
        if (decision.type() == Decision.Type.RETRY) {
            return Mono.empty();
        }
        boolean succeeded = decision.type() == Decision.Type.SUCCEED;
        Step step = def.step(run.stepIndex());
        if (run.kind() == StepKind.FORWARD) {
            if (exec.status() == ExecutionStatus.RUNNING) {
                if (succeeded || !step.stopsWorkflowOnFailure()) {
                    return advance(ch, exec, def, run.stepIndex());
                }
                return beginCompensation(ch, exec, def, "Step '" + step.id() + "' failed: " + decision.error(),
                        ExecutionStatus.FAILED);
            }
            if (exec.status() == ExecutionStatus.COMPENSATING) {
                Mono<Void> add = succeeded && step.compensate() != null
                        ? insertRuns(ch, exec, StepKind.COMPENSATE, def, List.of(run.stepIndex()), null)
                        : Mono.empty();
                return add.then(Mono.defer(() -> continueCompensation(ch, exec)));
            }
            return Mono.empty();
        }
        if (exec.status() != ExecutionStatus.COMPENSATING) {
            return Mono.empty();
        }
        if (succeeded) {
            return continueCompensation(ch, exec);
        }
        String error = "Compensation of step '" + step.id() + "' failed: " + decision.error();
        return skipPending(ch, exec, StepKind.COMPENSATE)
                .then(Mono.defer(() -> moveExecution(ch, exec, ExecutionStatus.NEEDS_ATTENTION, step.id(), error, true)))
                .then();
    }

    /** Releases the step after {@code fromIndex}, or finishes the execution when none is left. */
    private Mono<Void> advance(Changes ch, Execution exec, WorkflowDefinition def, int fromIndex) {
        int next = fromIndex + 1;
        if (next >= def.steps().size()) {
            return moveExecution(ch, exec, ExecutionStatus.SUCCEEDED, null, exec.error(), true).then();
        }
        String nextId = def.step(next).id();
        return optional(repo.latestForwardRun(exec.id(), next)).flatMap(found -> {
            if (found.isPresent() && found.get().status() == StepStatus.SUCCEEDED) {
                return advance(ch, exec, def, next);
            }
            Mono<Void> release = found.isPresent() && found.get().status() == StepStatus.WAITING
                    ? repo.makeDue(found.get().id()).flatMap(r -> event(ch, exec, ExecutionEvent.STEP_UPDATED, r))
                    : insertRuns(ch, exec, StepKind.FORWARD, def, List.of(next), next);
            return release.then(Mono.defer(() ->
                    moveExecution(ch, exec, ExecutionStatus.RUNNING, nextId, exec.error(), false))).then();
        });
    }

    /**
     * Skips remaining forward work and queues compensations, newest step first. Without anything to undo the
     * execution goes straight to {@code finalStatus}.
     */
    private Mono<Void> beginCompensation(Changes ch, Execution exec, WorkflowDefinition def, String error,
                                         ExecutionStatus finalStatus) {
        return skipPending(ch, exec, StepKind.FORWARD)
                .then(Mono.defer(() -> repo.compensableIndexes(exec.id()).collectList()))
                .flatMap(found -> repo.hasActiveRun(exec.id()).flatMap(inFlight -> {
                    List<Integer> indexes = found.stream()
                            .filter(i -> i < def.steps().size() && def.step(i).compensate() != null)
                            .toList();
                    if (indexes.isEmpty() && !inFlight) {
                        return moveExecution(ch, exec, finalStatus, null, error, true).then();
                    }
                    log.info("Execution {} compensating {} step(s)", exec.id(), indexes.size());
                    return moveExecution(ch, exec, ExecutionStatus.COMPENSATING, null, error, false)
                            .flatMap(compensating -> insertRuns(ch, compensating, StepKind.COMPENSATE, def, indexes, null)
                                    .then(Mono.defer(() -> continueCompensation(ch, compensating))));
                }));
    }

    /**
     * Starts the next compensation when nothing else is in flight, or finishes the execution once every
     * compensation is done.
     */
    private Mono<Void> continueCompensation(Changes ch, Execution exec) {
        return repo.hasActiveRun(exec.id()).flatMap(active -> {
            if (active) {
                return Mono.empty();
            }
            return optional(repo.nextPendingCompensation(exec.id())).flatMap(next -> {
                if (next.isPresent()) {
                    StepRun run = next.get();
                    return repo.makeDue(run.id())
                            .flatMap(r -> event(ch, exec, ExecutionEvent.STEP_UPDATED, r))
                            .then(Mono.defer(() -> moveExecution(ch, exec, ExecutionStatus.COMPENSATING, run.stepId(),
                                    exec.error(), false)))
                            .then();
                }
                ExecutionStatus done = CANCELLED_BY_REQUEST.equals(exec.error())
                        ? ExecutionStatus.CANCELLED
                        : ExecutionStatus.FAILED;
                return moveExecution(ch, exec, done, null, exec.error(), true).then();
            });
        });
    }

    private Mono<Execution> replay(Changes ch, Execution exec, WorkflowDefinition def, List<StepRun> runs) {
        Map<Integer, StepRun> latest = new HashMap<>();
        for (StepRun r : runs) {
            if (r.kind() == StepKind.FORWARD) {
                latest.merge(r.stepIndex(), r, (a, b) -> b.createdAt().isAfter(a.createdAt()) ? b : a);
            }
        }
        int resume = resumeIndex(def, latest);
        if (resume < 0) {
            return Mono.error(notReplayable("Every step already completed; nothing to replay"));
        }
        List<Integer> fresh = new ArrayList<>();
        for (int i = resume; i < def.steps().size(); i++) {
            StepRun r = latest.get(i);
            if (i == resume || r == null || r.status() != StepStatus.SUCCEEDED) {
                fresh.add(i);
            }
        }
        log.info("Execution {} replay from step {}", exec.id(), def.step(resume).id());
        return skipPending(ch, exec, null)
                .then(Mono.defer(() -> moveExecution(ch, exec, ExecutionStatus.RUNNING, def.step(resume).id(), null, false)))
                .flatMap(running -> insertRuns(ch, running, StepKind.FORWARD, def, fresh, resume).thenReturn(running));
    }

    /** First step whose latest forward run neither succeeded nor was a tolerated non-critical failure. */
    static int resumeIndex(WorkflowDefinition def, Map<Integer, StepRun> latest) {
        for (int i = 0; i < def.steps().size(); i++) {
            StepRun r = latest.get(i);
            if (r == null) {
                return i;
            }
            if (r.status() == StepStatus.SUCCEEDED) {
                continue;
            }
            if (r.status() == StepStatus.FAILED && !def.step(i).stopsWorkflowOnFailure()) {
                continue;
            }
            return i;
        }
        return -1;
    }

    // ================================================================ primitive changes

    private Mono<Execution> moveExecution(Changes ch, Execution current, ExecutionStatus to, String currentStep,
                                          String error, boolean finished) {
        if (!current.status().canMoveTo(to)) {
            return Mono.error(new IllegalTransitionException(
                    "Execution " + current.id() + " cannot move from " + current.status() + " to " + to));
        }
        return repo.update(current.id(), to, currentStep, error, finished)
                .flatMap(updated -> event(ch, updated, ExecutionEvent.EXECUTION_UPDATED, updated).thenReturn(updated))
                .doOnNext(updated -> {
                    if (current.status() != to) {
                        ch.statuses.add(to);
                        log.info("Execution {} {} -> {} (step {}){}", current.id(), current.status(), to,
                                currentStep, error == null ? "" : ": " + error);
                    }
                });
    }

    private Mono<StepRun> finishRun(Changes ch, Execution exec, StepRun run, StepStatus to, JsonNode output,
                                    Double delaySeconds, int attemptDelta) {
        if (!run.status().canMoveTo(to)) {
            return Mono.error(new IllegalTransitionException(
                    "Step run " + run.id() + " cannot move from " + run.status() + " to " + to));
        }
        Double delay = to == StepStatus.RETRY_SCHEDULED ? (delaySeconds == null ? 0.0 : delaySeconds) : null;
        return repo.finishRun(run.id(), run.lockedBy(), run.attempt(), to, output, delay, attemptDelta)
                .switchIfEmpty(Mono.error(new LeaseLost()))
                .flatMap(updated -> event(ch, exec, ExecutionEvent.STEP_UPDATED, updated).thenReturn(updated))
                .doOnNext(updated -> log.info("Execution {} step {} ({}) {} -> {} attempt {}", exec.id(), run.stepId(),
                        run.kind(), run.status(), to, updated.attempt()));
    }

    private Mono<Void> insertRuns(Changes ch, Execution exec, StepKind kind, WorkflowDefinition def,
                                  List<Integer> indexes, Integer dueIndex) {
        if (indexes.isEmpty()) {
            return Mono.empty();
        }
        List<String> ids = indexes.stream().map(i -> def.step(i).id()).toList();
        return repo.insertRuns(exec.id(), kind, ids, indexes, dueIndex)
                .concatMap(r -> event(ch, exec, ExecutionEvent.STEP_UPDATED, r))
                .then();
    }

    private Mono<Void> skipPending(Changes ch, Execution exec, StepKind kind) {
        return repo.skipPending(exec.id(), kind)
                .concatMap(r -> {
                    log.info("Execution {} step {} ({}) skipped", exec.id(), r.stepId(), r.kind());
                    return event(ch, exec, ExecutionEvent.STEP_UPDATED, r);
                })
                .then();
    }

    // ================================================================ events

    private Mono<Void> event(Changes ch, Execution exec, String type, Object payload) {
        return event(ch, exec.id(), exec.workflowId(), type, payload);
    }

    private Mono<Void> event(Changes ch, UUID executionId, UUID workflowId, String type, Object payload) {
        return Mono.defer(() -> {
            JsonNode data = mapper.valueToTree(payload);
            return repo.insertEvent(executionId, type, data.toString())
                    .doOnNext(ev -> ch.events.add(new LiveEvent(ev.id(), type, executionId, workflowId, ev.at(), data)))
                    .then();
        });
    }

    private Mono<Void> stepEvents(Changes ch, List<ClaimedRun> claimed) {
        if (claimed.isEmpty()) {
            return Mono.empty();
        }
        Map<UUID, UUID> workflowByExecution = new HashMap<>();
        List<NewEvent> rows = new ArrayList<>();
        for (ClaimedRun c : claimed) {
            workflowByExecution.put(c.run().executionId(), c.workflowId());
            rows.add(new NewEvent(c.run().executionId(), ExecutionEvent.STEP_UPDATED,
                    mapper.valueToTree(c.run()).toString()));
        }
        return repo.insertEvents(rows)
                .doOnNext(ev -> ch.events.add(new LiveEvent(ev.id(), ev.type(), ev.executionId(),
                        workflowByExecution.get(ev.executionId()), ev.at(), ev.payload())))
                .then();
    }

    // ================================================================ transaction plumbing

    /** Runs {@code work} in a transaction; after commit, publishes collected events and updates metrics. */
    private <T> Mono<T> inTx(Function<Changes, Mono<T>> work) {
        return Mono.defer(() -> {
                    Changes ch = new Changes();
                    return tx.transactional(Mono.defer(() -> work.apply(ch)))
                            .map(Optional::of)
                            .defaultIfEmpty(Optional.empty())
                            .flatMap(result -> afterCommit(ch).then(Mono.justOrEmpty(result)));
                })
                .retryWhen(Retry.backoff(3, Duration.ofMillis(20))
                        .filter(e -> e instanceof TransientDataAccessException)
                        .onRetryExhaustedThrow((spec, signal) -> signal.failure()));
    }

    private Mono<Void> afterCommit(Changes ch) {
        for (ExecutionStatus s : ch.statuses) {
            meters.counter("devrelay.executions", "status", s.name()).increment();
        }
        List<LiveEvent> events;
        synchronized (ch.events) {
            events = new ArrayList<>(ch.events);
        }
        return Flux.fromIterable(events).concatMap(hub::publish).then();
    }

    private static <T> Mono<Optional<T>> optional(Mono<T> mono) {
        return mono.map(Optional::of).defaultIfEmpty(Optional.empty());
    }

    private static ApiException notReplayable(String message) {
        return ApiException.conflict("NOT_REPLAYABLE", message);
    }

    /** The lease on a run was taken over by another instance; the transaction is rolled back. */
    private static final class LeaseLost extends RuntimeException {
        LeaseLost() {
            super("lease lost", null, false, false);
        }
    }
}
