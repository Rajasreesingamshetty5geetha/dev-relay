CREATE TABLE workflows (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    name            text        NOT NULL,
    current_version int         NOT NULL,
    webhook_secret  text        NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_workflows_name UNIQUE (name)
);

CREATE TABLE workflow_versions (
    workflow_id uuid        NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    version     int         NOT NULL,
    definition  jsonb       NOT NULL,
    created_at  timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (workflow_id, version)
);

CREATE TABLE executions (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    workflow_id  uuid        NOT NULL REFERENCES workflows (id) ON DELETE CASCADE,
    version      int         NOT NULL,
    trigger_key  text        NOT NULL,
    input        jsonb       NOT NULL,
    status       text        NOT NULL,
    current_step text,
    error        text,
    started_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    finished_at  timestamptz,
    CONSTRAINT uq_executions_trigger UNIQUE (workflow_id, trigger_key),
    CONSTRAINT ck_executions_status CHECK (status IN
        ('PENDING', 'RUNNING', 'SUCCEEDED', 'COMPENSATING', 'FAILED', 'NEEDS_ATTENTION', 'CANCELLED'))
);

CREATE INDEX ix_executions_started ON executions (started_at DESC);
CREATE INDEX ix_executions_workflow_started ON executions (workflow_id, started_at DESC);
CREATE INDEX ix_executions_status ON executions (status);

CREATE TABLE step_runs (
    id           uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    execution_id uuid        NOT NULL REFERENCES executions (id) ON DELETE CASCADE,
    step_id      text        NOT NULL,
    step_index   int         NOT NULL,
    kind         text        NOT NULL,
    status       text        NOT NULL,
    attempt      int         NOT NULL DEFAULT 0,
    next_run_at  timestamptz,
    locked_until timestamptz,
    locked_by    text,
    output       jsonb,
    created_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at   timestamptz NOT NULL DEFAULT clock_timestamp(),
    CONSTRAINT ck_step_runs_kind CHECK (kind IN ('FORWARD', 'COMPENSATE')),
    CONSTRAINT ck_step_runs_status CHECK (status IN
        ('WAITING', 'RUNNING', 'RETRY_SCHEDULED', 'SUCCEEDED', 'FAILED', 'SKIPPED'))
);

CREATE INDEX ix_step_runs_due ON step_runs (status, next_run_at);
CREATE INDEX ix_step_runs_execution ON step_runs (execution_id, step_index);

CREATE TABLE attempts (
    id              uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    step_run_id     uuid        NOT NULL REFERENCES step_runs (id) ON DELETE CASCADE,
    attempt_no      int         NOT NULL,
    request         jsonb,
    response_status int,
    response_body   text,
    error           text,
    outcome         text        NOT NULL,
    duration_ms     int,
    started_at      timestamptz NOT NULL,
    CONSTRAINT ck_attempts_outcome CHECK (outcome IN ('SUCCESS', 'RETRYABLE', 'FINAL', 'UNKNOWN'))
);

CREATE INDEX ix_attempts_step_run ON attempts (step_run_id, started_at);

CREATE TABLE execution_events (
    id           bigserial PRIMARY KEY,
    execution_id uuid        NOT NULL REFERENCES executions (id) ON DELETE CASCADE,
    type         text        NOT NULL,
    payload      jsonb       NOT NULL,
    at           timestamptz NOT NULL DEFAULT clock_timestamp()
);

CREATE INDEX ix_execution_events_execution ON execution_events (execution_id, id);

CREATE TABLE secrets (
    name       text PRIMARY KEY,
    value      text        NOT NULL,
    created_at timestamptz NOT NULL DEFAULT now()
);
