package com.devrelay.engine.repository;

import com.devrelay.engine.domain.Attempt;
import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.ClaimedRun;
import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionEvent;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.domain.StepKind;
import com.devrelay.engine.domain.StepRun;
import com.devrelay.engine.domain.StepStatus;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.r2dbc.spi.Row;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.r2dbc.core.DatabaseClient.GenericExecuteSpec;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Repository
public class ExecutionRepository {

    /** An event row waiting to be inserted. */
    public record NewEvent(UUID executionId, String type, String payload) {
    }

    private static final String CLAIMED_COLUMNS = """
            RETURNING s.*,
                      (SELECT e.workflow_id FROM executions e WHERE e.id = s.execution_id) AS workflow_id,
                      now() AS claimed_at""";

    private final DatabaseClient db;
    private final ObjectMapper mapper;

    public ExecutionRepository(DatabaseClient db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    // ---------------------------------------------------------------- executions

    /** Inserts a new execution; empty when one with the same trigger key already exists. */
    public Mono<Execution> insertIfAbsent(UUID workflowId, int version, String triggerKey, JsonNode input,
                                          String currentStep) {
        GenericExecuteSpec spec = db.sql("""
                        INSERT INTO executions (workflow_id, version, trigger_key, input, status, current_step)
                        VALUES (:workflowId, :version, :triggerKey, :input, 'PENDING', :currentStep)
                        ON CONFLICT (workflow_id, trigger_key) DO NOTHING
                        RETURNING *""")
                .bind("workflowId", workflowId)
                .bind("version", version)
                .bind("triggerKey", triggerKey);
        spec = Sql.bindJson(spec, "input", input);
        spec = Sql.bind(spec, "currentStep", currentStep, String.class);
        return spec.map((row, md) -> execution(row)).one();
    }

    public Mono<Execution> findByTriggerKey(UUID workflowId, String triggerKey) {
        return db.sql("SELECT * FROM executions WHERE workflow_id = :workflowId AND trigger_key = :triggerKey")
                .bind("workflowId", workflowId)
                .bind("triggerKey", triggerKey)
                .map((row, md) -> execution(row))
                .one();
    }

    public Mono<Execution> find(UUID id) {
        return db.sql("SELECT * FROM executions WHERE id = :id")
                .bind("id", id)
                .map((row, md) -> execution(row))
                .one();
    }

    /** Selects the execution row FOR UPDATE, serialising every state change of one execution. */
    public Mono<Execution> lock(UUID id) {
        return db.sql("SELECT * FROM executions WHERE id = :id FOR UPDATE")
                .bind("id", id)
                .map((row, md) -> execution(row))
                .one();
    }

    public Mono<Execution> update(UUID id, ExecutionStatus status, String currentStep, String error, boolean finished) {
        GenericExecuteSpec spec = db.sql("""
                        UPDATE executions
                           SET status = :status,
                               current_step = :currentStep,
                               error = :error,
                               finished_at = CASE WHEN :finished THEN now() ELSE NULL END
                         WHERE id = :id
                        RETURNING *""")
                .bind("id", id)
                .bind("status", status.name())
                .bind("finished", finished);
        spec = Sql.bind(spec, "currentStep", currentStep, String.class);
        spec = Sql.bind(spec, "error", error, String.class);
        return spec.map((row, md) -> execution(row)).one();
    }

    public Flux<Execution> list(UUID workflowId, ExecutionStatus status, Instant before, int limit) {
        StringBuilder sql = new StringBuilder("SELECT * FROM executions WHERE 1 = 1");
        if (workflowId != null) {
            sql.append(" AND workflow_id = :workflowId");
        }
        if (status != null) {
            sql.append(" AND status = :status");
        }
        if (before != null) {
            sql.append(" AND started_at < :before");
        }
        sql.append(" ORDER BY started_at DESC LIMIT :limit");
        GenericExecuteSpec spec = db.sql(sql.toString()).bind("limit", limit);
        if (workflowId != null) {
            spec = spec.bind("workflowId", workflowId);
        }
        if (status != null) {
            spec = spec.bind("status", status.name());
        }
        if (before != null) {
            spec = spec.bind("before", before);
        }
        return spec.map((row, md) -> execution(row)).all();
    }

    public Mono<Map<String, Long>> countByStatus() {
        return db.sql("SELECT status, count(*) AS c FROM executions GROUP BY status")
                .map((row, md) -> Map.entry(row.get("status", String.class), row.get("c", Long.class)))
                .all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue, LinkedHashMap::new);
    }

    // ---------------------------------------------------------------- step runs

    /**
     * Inserts WAITING runs for the given step indexes. The run whose index equals {@code dueIndex} becomes due
     * immediately; the others wait with no next_run_at until they are released.
     */
    public Flux<StepRun> insertRuns(UUID executionId, StepKind kind, List<String> stepIds, List<Integer> indexes,
                                    Integer dueIndex) {
        GenericExecuteSpec spec = db.sql("""
                        INSERT INTO step_runs (execution_id, step_id, step_index, kind, status, attempt, next_run_at)
                        SELECT :executionId, x.step_id, x.step_index, :kind, 'WAITING', 0,
                               CASE WHEN x.step_index = :dueIndex THEN now() END
                          FROM unnest(CAST(:stepIds AS text[]), CAST(:indexes AS int[])) AS x(step_id, step_index)
                        RETURNING *""")
                .bind("executionId", executionId)
                .bind("kind", kind.name())
                .bind("stepIds", stepIds.toArray(new String[0]))
                .bind("indexes", indexes.toArray(new Integer[0]));
        spec = Sql.bind(spec, "dueIndex", dueIndex, Integer.class);
        return spec.map((row, md) -> stepRun(row)).all();
    }

    /** Claims due runs with SKIP LOCKED so that several instances never take the same row. */
    public Flux<ClaimedRun> claimDue(int limit, String owner, double leaseSeconds) {
        return db.sql("""
                        UPDATE step_runs s
                           SET status = 'RUNNING',
                               attempt = s.attempt + 1,
                               locked_by = :owner,
                               locked_until = now() + CAST(:leaseSeconds AS float8) * interval '1 second',
                               updated_at = now()
                         WHERE s.id IN (SELECT id FROM step_runs
                                         WHERE status IN ('WAITING', 'RETRY_SCHEDULED')
                                           AND next_run_at <= now()
                                         ORDER BY next_run_at
                                         LIMIT :limit
                                         FOR UPDATE SKIP LOCKED)
                        """ + CLAIMED_COLUMNS)
                .bind("owner", owner)
                .bind("leaseSeconds", leaseSeconds)
                .bind("limit", limit)
                .map((row, md) -> claimed(row))
                .all();
    }

    /** Returns RUNNING rows whose lease ran out to RETRY_SCHEDULED, due now. */
    public Flux<ClaimedRun> releaseExpired(int limit) {
        return db.sql("""
                        UPDATE step_runs s
                           SET status = 'RETRY_SCHEDULED',
                               next_run_at = now(),
                               locked_by = NULL,
                               locked_until = NULL,
                               updated_at = now()
                         WHERE s.id IN (SELECT id FROM step_runs
                                         WHERE status = 'RUNNING' AND locked_until < now()
                                         ORDER BY locked_until
                                         LIMIT :limit
                                         FOR UPDATE SKIP LOCKED)
                        """ + CLAIMED_COLUMNS)
                .bind("limit", limit)
                .map((row, md) -> claimed(row))
                .all();
    }

    /**
     * Finishes the attempt held by {@code owner}. Empty when the lease was lost in the meantime, in which case
     * nothing is changed.
     */
    public Mono<StepRun> finishRun(UUID runId, String owner, int attempt, StepStatus status, JsonNode output,
                                   Double delaySeconds, int attemptDelta) {
        GenericExecuteSpec spec = db.sql("""
                        UPDATE step_runs
                           SET status = :status,
                               output = COALESCE(:output, output),
                               attempt = attempt + :attemptDelta,
                               next_run_at = now() + CAST(:delaySeconds AS float8) * interval '1 second',
                               locked_by = NULL,
                               locked_until = NULL,
                               updated_at = now()
                         WHERE id = :id AND status = 'RUNNING' AND locked_by = :owner AND attempt = :attempt
                        RETURNING *""")
                .bind("id", runId)
                .bind("owner", owner)
                .bind("attempt", attempt)
                .bind("status", status.name())
                .bind("attemptDelta", attemptDelta);
        spec = Sql.bindJson(spec, "output", output);
        spec = Sql.bind(spec, "delaySeconds", delaySeconds, Double.class);
        return spec.map((row, md) -> stepRun(row)).one();
    }

    public Mono<StepRun> makeDue(UUID runId) {
        return db.sql("""
                        UPDATE step_runs SET next_run_at = now(), updated_at = now()
                         WHERE id = :id AND status = 'WAITING'
                        RETURNING *""")
                .bind("id", runId)
                .map((row, md) -> stepRun(row))
                .one();
    }

    /** Marks every not-yet-started run of the execution as SKIPPED; {@code kind} null means both kinds. */
    public Flux<StepRun> skipPending(UUID executionId, StepKind kind) {
        String sql = """
                UPDATE step_runs SET status = 'SKIPPED', next_run_at = NULL, updated_at = now()
                 WHERE execution_id = :id AND status IN ('WAITING', 'RETRY_SCHEDULED')""";
        if (kind != null) {
            sql += " AND kind = :kind";
        }
        GenericExecuteSpec spec = db.sql(sql + " RETURNING *").bind("id", executionId);
        if (kind != null) {
            spec = spec.bind("kind", kind.name());
        }
        return spec.map((row, md) -> stepRun(row)).all();
    }

    public Mono<StepRun> latestForwardRun(UUID executionId, int stepIndex) {
        return db.sql("""
                        SELECT * FROM step_runs
                         WHERE execution_id = :id AND kind = 'FORWARD' AND step_index = :idx
                         ORDER BY created_at DESC LIMIT 1""")
                .bind("id", executionId)
                .bind("idx", stepIndex)
                .map((row, md) -> stepRun(row))
                .one();
    }

    public Mono<StepRun> nextPendingCompensation(UUID executionId) {
        return db.sql("""
                        SELECT * FROM step_runs
                         WHERE execution_id = :id AND kind = 'COMPENSATE' AND status = 'WAITING' AND next_run_at IS NULL
                         ORDER BY step_index DESC, created_at DESC LIMIT 1""")
                .bind("id", executionId)
                .map((row, md) -> stepRun(row))
                .one();
    }

    /** True when a run is executing or is scheduled to execute. */
    public Mono<Boolean> hasActiveRun(UUID executionId) {
        return db.sql("""
                        SELECT EXISTS (SELECT 1 FROM step_runs
                                        WHERE execution_id = :id
                                          AND (status = 'RUNNING'
                                               OR (status IN ('WAITING', 'RETRY_SCHEDULED') AND next_run_at IS NOT NULL)))
                               AS active""")
                .bind("id", executionId)
                .map((row, md) -> Boolean.TRUE.equals(row.get("active", Boolean.class)))
                .one();
    }

    /** Indexes of steps whose latest forward run succeeded and that have not been compensated successfully yet. */
    public Flux<Integer> compensableIndexes(UUID executionId) {
        return db.sql("""
                        SELECT DISTINCT f.step_index FROM step_runs f
                         WHERE f.execution_id = :id AND f.kind = 'FORWARD' AND f.status = 'SUCCEEDED'
                           AND NOT EXISTS (SELECT 1 FROM step_runs c
                                            WHERE c.execution_id = f.execution_id AND c.kind = 'COMPENSATE'
                                              AND c.step_index = f.step_index AND c.status = 'SUCCEEDED')
                         ORDER BY f.step_index""")
                .bind("id", executionId)
                .map((row, md) -> Sql.intValue(row, "step_index"))
                .all();
    }

    /** Latest recorded output per forward step, keyed by step id. */
    public Mono<Map<String, JsonNode>> stepOutputs(UUID executionId) {
        return db.sql("""
                        SELECT DISTINCT ON (step_index) step_id, output FROM step_runs
                         WHERE execution_id = :id AND kind = 'FORWARD' AND status IN ('SUCCEEDED', 'FAILED')
                           AND output IS NOT NULL
                         ORDER BY step_index, created_at DESC""")
                .bind("id", executionId)
                .map((row, md) -> Map.entry(row.get("step_id", String.class), Sql.json(mapper, row, "output")))
                .all()
                .collectMap(Map.Entry::getKey, Map.Entry::getValue);
    }

    public Flux<StepRun> runsForExecution(UUID executionId) {
        return db.sql("SELECT * FROM step_runs WHERE execution_id = :id ORDER BY created_at, step_index")
                .bind("id", executionId)
                .map((row, md) -> stepRun(row))
                .all();
    }

    public Mono<Long> countRetryBacklog() {
        return db.sql("SELECT count(*) AS c FROM step_runs WHERE status = 'RETRY_SCHEDULED'")
                .map((row, md) -> row.get("c", Long.class))
                .one();
    }

    // ---------------------------------------------------------------- attempts

    public Mono<Attempt> insertAttempt(Attempt a) {
        GenericExecuteSpec spec = db.sql("""
                        INSERT INTO attempts (step_run_id, attempt_no, request, response_status, response_body, error,
                                              outcome, duration_ms, started_at)
                        VALUES (:runId, :attemptNo, :request, :responseStatus, :responseBody, :error,
                                :outcome, :durationMs, COALESCE(:startedAt, now()))
                        RETURNING *""")
                .bind("runId", a.stepRunId())
                .bind("attemptNo", a.attemptNo())
                .bind("outcome", a.outcome().name());
        spec = Sql.bindJson(spec, "request", a.request());
        spec = Sql.bind(spec, "responseStatus", a.responseStatus(), Integer.class);
        spec = Sql.bind(spec, "responseBody", a.responseBody(), String.class);
        spec = Sql.bind(spec, "error", a.error(), String.class);
        spec = Sql.bind(spec, "durationMs", a.durationMs(), Integer.class);
        spec = Sql.bind(spec, "startedAt", a.startedAt(), Instant.class);
        return spec.map((row, md) -> attempt(row)).one();
    }

    public Mono<AttemptOutcome> lastAttemptOutcome(UUID runId) {
        return db.sql("SELECT outcome FROM attempts WHERE step_run_id = :id ORDER BY started_at DESC, attempt_no DESC LIMIT 1")
                .bind("id", runId)
                .map((row, md) -> AttemptOutcome.valueOf(row.get("outcome", String.class)))
                .one();
    }

    public Flux<Attempt> attemptsForExecution(UUID executionId) {
        return db.sql("""
                        SELECT a.* FROM attempts a JOIN step_runs s ON s.id = a.step_run_id
                         WHERE s.execution_id = :id
                         ORDER BY a.started_at, a.attempt_no""")
                .bind("id", executionId)
                .map((row, md) -> attempt(row))
                .all();
    }

    // ---------------------------------------------------------------- events

    public Mono<ExecutionEvent> insertEvent(UUID executionId, String type, String payload) {
        return db.sql("""
                        INSERT INTO execution_events (execution_id, type, payload)
                        VALUES (:id, :type, CAST(:payload AS jsonb))
                        RETURNING *""")
                .bind("id", executionId)
                .bind("type", type)
                .bind("payload", payload)
                .map((row, md) -> event(row))
                .one();
    }

    public Flux<ExecutionEvent> insertEvents(List<NewEvent> events) {
        if (events.isEmpty()) {
            return Flux.empty();
        }
        return db.sql("""
                        INSERT INTO execution_events (execution_id, type, payload)
                        SELECT CAST(x.e AS uuid), x.t, CAST(x.p AS jsonb)
                          FROM unnest(CAST(:ids AS text[]), CAST(:types AS text[]), CAST(:payloads AS text[]))
                               WITH ORDINALITY AS x(e, t, p, n)
                         ORDER BY x.n
                        RETURNING *""")
                .bind("ids", events.stream().map(e -> e.executionId().toString()).toArray(String[]::new))
                .bind("types", events.stream().map(NewEvent::type).toArray(String[]::new))
                .bind("payloads", events.stream().map(NewEvent::payload).toArray(String[]::new))
                .map((row, md) -> event(row))
                .all();
    }

    public Flux<ExecutionEvent> eventsForExecution(UUID executionId, long afterId, int limit) {
        return db.sql("""
                        SELECT * FROM execution_events WHERE execution_id = :id AND id > :after
                         ORDER BY id LIMIT :limit""")
                .bind("id", executionId)
                .bind("after", afterId)
                .bind("limit", limit)
                .map((row, md) -> event(row))
                .all();
    }

    public Flux<ExecutionEvent> eventsForWorkflow(UUID workflowId, long afterId, int limit) {
        return db.sql("""
                        SELECT ev.* FROM execution_events ev JOIN executions e ON e.id = ev.execution_id
                         WHERE e.workflow_id = :id AND ev.id > :after
                         ORDER BY ev.id LIMIT :limit""")
                .bind("id", workflowId)
                .bind("after", afterId)
                .bind("limit", limit)
                .map((row, md) -> event(row))
                .all();
    }

    public Mono<Long> maxEventId() {
        return db.sql("SELECT COALESCE(MAX(id), 0) AS max_id FROM execution_events")
                .map((row, md) -> row.get("max_id", Long.class))
                .one();
    }

    // ---------------------------------------------------------------- mapping

    private Execution execution(Row row) {
        return new Execution(
                row.get("id", UUID.class),
                row.get("workflow_id", UUID.class),
                Sql.intValue(row, "version"),
                row.get("trigger_key", String.class),
                Sql.json(mapper, row, "input"),
                ExecutionStatus.valueOf(row.get("status", String.class)),
                row.get("current_step", String.class),
                row.get("error", String.class),
                row.get("started_at", Instant.class),
                row.get("finished_at", Instant.class));
    }

    private StepRun stepRun(Row row) {
        return new StepRun(
                row.get("id", UUID.class),
                row.get("execution_id", UUID.class),
                row.get("step_id", String.class),
                Sql.intValue(row, "step_index"),
                StepKind.valueOf(row.get("kind", String.class)),
                StepStatus.valueOf(row.get("status", String.class)),
                Sql.intValue(row, "attempt"),
                row.get("next_run_at", Instant.class),
                row.get("locked_until", Instant.class),
                row.get("locked_by", String.class),
                Sql.json(mapper, row, "output"),
                row.get("created_at", Instant.class),
                row.get("updated_at", Instant.class));
    }

    private ClaimedRun claimed(Row row) {
        return new ClaimedRun(stepRun(row), row.get("workflow_id", UUID.class), row.get("claimed_at", Instant.class));
    }

    private Attempt attempt(Row row) {
        return new Attempt(
                row.get("id", UUID.class),
                row.get("step_run_id", UUID.class),
                Sql.intValue(row, "attempt_no"),
                Sql.json(mapper, row, "request"),
                row.get("response_status", Integer.class),
                row.get("response_body", String.class),
                row.get("error", String.class),
                AttemptOutcome.valueOf(row.get("outcome", String.class)),
                row.get("duration_ms", Integer.class),
                row.get("started_at", Instant.class));
    }

    private ExecutionEvent event(Row row) {
        return new ExecutionEvent(
                row.get("id", Long.class),
                row.get("execution_id", UUID.class),
                row.get("type", String.class),
                Sql.json(mapper, row, "payload"),
                row.get("at", Instant.class));
    }
}
