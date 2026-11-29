package com.devrelay.engine.repository;

import com.devrelay.engine.domain.Workflow;
import com.devrelay.engine.dto.SecretView;
import com.devrelay.engine.dto.VersionView;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.r2dbc.spi.Row;
import java.time.Instant;
import java.util.Collection;
import java.util.UUID;
import org.springframework.r2dbc.core.DatabaseClient;
import org.springframework.stereotype.Repository;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Repository
public class WorkflowRepository {

    /** Summary row: workflow plus today's execution count and the latest execution status. */
    public record SummaryRow(Workflow workflow, long executionsToday, String lastStatus) {
    }

    /** A stored secret value, still encrypted. */
    public record SecretRow(String name, String value) {
    }

    private final DatabaseClient db;
    private final ObjectMapper mapper;

    public WorkflowRepository(DatabaseClient db, ObjectMapper mapper) {
        this.db = db;
        this.mapper = mapper;
    }

    public Mono<Workflow> insert(String name, String encryptedSecret) {
        return db.sql("""
                        INSERT INTO workflows (name, current_version, webhook_secret)
                        VALUES (:name, 1, :secret)
                        RETURNING *""")
                .bind("name", name)
                .bind("secret", encryptedSecret)
                .map((row, md) -> workflow(row))
                .one();
    }

    public Mono<Void> insertVersion(UUID workflowId, int version, JsonNode definition) {
        return Sql.bindJson(db.sql("""
                                INSERT INTO workflow_versions (workflow_id, version, definition)
                                VALUES (:id, :version, :definition)""")
                        .bind("id", workflowId)
                        .bind("version", version), "definition", definition)
                .then();
    }

    public Mono<Workflow> find(UUID id) {
        return db.sql("SELECT * FROM workflows WHERE id = :id")
                .bind("id", id)
                .map((row, md) -> workflow(row))
                .one();
    }

    public Mono<Workflow> lock(UUID id) {
        return db.sql("SELECT * FROM workflows WHERE id = :id FOR UPDATE")
                .bind("id", id)
                .map((row, md) -> workflow(row))
                .one();
    }

    public Mono<Workflow> findByName(String name) {
        return db.sql("SELECT * FROM workflows WHERE name = :name")
                .bind("name", name)
                .map((row, md) -> workflow(row))
                .one();
    }

    public Mono<Workflow> update(UUID id, String name, int version) {
        return db.sql("""
                        UPDATE workflows SET name = :name, current_version = :version, updated_at = now()
                        WHERE id = :id
                        RETURNING *""")
                .bind("id", id)
                .bind("name", name)
                .bind("version", version)
                .map((row, md) -> workflow(row))
                .one();
    }

    public Mono<Long> delete(UUID id) {
        return db.sql("DELETE FROM workflows WHERE id = :id").bind("id", id).fetch().rowsUpdated();
    }

    public Flux<SummaryRow> summaries() {
        return db.sql("""
                        SELECT w.*,
                               (SELECT count(*) FROM executions e
                                 WHERE e.workflow_id = w.id
                                   AND e.started_at >= (date_trunc('day', now() AT TIME ZONE 'UTC') AT TIME ZONE 'UTC'))
                                   AS executions_today,
                               (SELECT e.status FROM executions e
                                 WHERE e.workflow_id = w.id
                                 ORDER BY e.started_at DESC LIMIT 1) AS last_status
                          FROM workflows w
                         ORDER BY w.name""")
                .map((row, md) -> new SummaryRow(
                        workflow(row),
                        row.get("executions_today", Long.class),
                        row.get("last_status", String.class)))
                .all();
    }

    public Mono<JsonNode> definition(UUID workflowId, int version) {
        return db.sql("SELECT definition FROM workflow_versions WHERE workflow_id = :id AND version = :version")
                .bind("id", workflowId)
                .bind("version", version)
                .map((row, md) -> Sql.json(mapper, row, "definition"))
                .one();
    }

    public Flux<VersionView> versions(UUID workflowId) {
        return db.sql("SELECT * FROM workflow_versions WHERE workflow_id = :id ORDER BY version DESC")
                .bind("id", workflowId)
                .map((row, md) -> new VersionView(
                        Sql.intValue(row, "version"),
                        Sql.json(mapper, row, "definition"),
                        row.get("created_at", Instant.class)))
                .all();
    }

    public Mono<SecretView> upsertSecret(String name, String encryptedValue) {
        return db.sql("""
                        INSERT INTO secrets (name, value) VALUES (:name, :value)
                        ON CONFLICT (name) DO UPDATE SET value = EXCLUDED.value
                        RETURNING name, created_at""")
                .bind("name", name)
                .bind("value", encryptedValue)
                .map((row, md) -> new SecretView(row.get("name", String.class), row.get("created_at", Instant.class)))
                .one();
    }

    public Flux<SecretRow> findSecrets(Collection<String> names) {
        if (names.isEmpty()) {
            return Flux.empty();
        }
        return db.sql("SELECT name, value FROM secrets WHERE name IN (:names)")
                .bind("names", names)
                .map((row, md) -> new SecretRow(row.get("name", String.class), row.get("value", String.class)))
                .all();
    }

    public Flux<SecretView> listSecrets() {
        return db.sql("SELECT name, created_at FROM secrets ORDER BY name")
                .map((row, md) -> new SecretView(row.get("name", String.class), row.get("created_at", Instant.class)))
                .all();
    }

    public Mono<Long> deleteSecret(String name) {
        return db.sql("DELETE FROM secrets WHERE name = :name").bind("name", name).fetch().rowsUpdated();
    }

    private static Workflow workflow(Row row) {
        return new Workflow(
                row.get("id", UUID.class),
                row.get("name", String.class),
                Sql.intValue(row, "current_version"),
                row.get("webhook_secret", String.class),
                row.get("created_at", Instant.class),
                row.get("updated_at", Instant.class));
    }
}
