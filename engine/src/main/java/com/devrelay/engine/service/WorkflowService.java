package com.devrelay.engine.service;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.domain.Workflow;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.dto.VersionView;
import com.devrelay.engine.dto.WorkflowCreated;
import com.devrelay.engine.dto.WorkflowSummary;
import com.devrelay.engine.dto.WorkflowView;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.repository.WorkflowRepository;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.reactive.TransactionalOperator;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@Service
public class WorkflowService {

    private static final Logger log = LoggerFactory.getLogger(WorkflowService.class);

    /** A workflow together with its current definition, as needed by webhook intake. */
    public record HookTarget(Workflow workflow, WorkflowDefinition definition) {
    }

    private final WorkflowRepository repo;
    private final DefinitionValidator validator;
    private final CryptoService crypto;
    private final TransactionalOperator tx;
    private final ObjectMapper mapper;
    private final String baseUrl;
    private final Map<String, WorkflowDefinition> definitions = new ConcurrentHashMap<>();

    public WorkflowService(WorkflowRepository repo, DefinitionValidator validator, CryptoService crypto,
                           TransactionalOperator tx, ObjectMapper mapper, DevRelayProperties props) {
        this.repo = repo;
        this.validator = validator;
        this.crypto = crypto;
        this.tx = tx;
        this.mapper = mapper;
        this.baseUrl = props.publicBaseUrl().replaceAll("/+$", "");
    }

    public Mono<WorkflowCreated> create(JsonNode definitionJson) {
        return Mono.defer(() -> {
            WorkflowDefinition def = validator.parse(definitionJson);
            String secret = crypto.randomHex(32);
            Mono<Workflow> insert = repo.findByName(def.name())
                    .flatMap(existing -> Mono.<Workflow>error(nameTaken(def.name())))
                    .switchIfEmpty(Mono.defer(() -> repo.insert(def.name(), crypto.encrypt(secret))))
                    .flatMap(w -> repo.insertVersion(w.id(), 1, toJson(def)).thenReturn(w));
            return tx.transactional(insert)
                    .doOnNext(w -> {
                        definitions.put(key(w.id(), 1), def);
                        log.info("Workflow {} created as {} version 1", def.name(), w.id());
                    })
                    .map(w -> new WorkflowCreated(w.id(), w.name(), 1, webhookUrl(w.id()), secret));
        });
    }

    public Mono<WorkflowView> update(UUID id, JsonNode definitionJson) {
        return Mono.defer(() -> {
            WorkflowDefinition def = validator.parse(definitionJson);
            Mono<Workflow> change = repo.lock(id)
                    .switchIfEmpty(Mono.error(ApiException.notFound("Workflow " + id + " not found")))
                    .flatMap(current -> {
                        Mono<Void> nameCheck = current.name().equals(def.name())
                                ? Mono.empty()
                                : repo.findByName(def.name()).flatMap(other -> Mono.error(nameTaken(def.name())));
                        int next = current.currentVersion() + 1;
                        return nameCheck
                                .then(repo.insertVersion(id, next, toJson(def)))
                                .then(repo.update(id, def.name(), next));
                    });
            return tx.transactional(change)
                    .doOnNext(w -> {
                        definitions.put(key(w.id(), w.currentVersion()), def);
                        log.info("Workflow {} updated to version {}", w.id(), w.currentVersion());
                    })
                    .map(w -> view(w, toJson(def)));
        });
    }

    public Flux<WorkflowSummary> list() {
        return repo.summaries().map(s -> new WorkflowSummary(
                s.workflow().id(),
                s.workflow().name(),
                s.workflow().currentVersion(),
                webhookUrl(s.workflow().id()),
                s.executionsToday(),
                s.lastStatus(),
                s.workflow().createdAt(),
                s.workflow().updatedAt()));
    }

    public Mono<WorkflowView> get(UUID id) {
        return requireWorkflow(id)
                .flatMap(w -> repo.definition(id, w.currentVersion()).map(def -> view(w, def)));
    }

    public Flux<VersionView> versions(UUID id) {
        return requireWorkflow(id).thenMany(repo.versions(id));
    }

    public Mono<VersionView> version(UUID id, int version) {
        return repo.versions(id)
                .filter(v -> v.version() == version)
                .next()
                .switchIfEmpty(Mono.error(ApiException.notFound("Workflow " + id + " has no version " + version)));
    }

    public Mono<Void> delete(UUID id) {
        return repo.delete(id)
                .flatMap(n -> n == 0 ? Mono.error(ApiException.notFound("Workflow " + id + " not found")) : Mono.empty())
                .doOnSuccess(v -> {
                    definitions.keySet().removeIf(k -> k.startsWith(id + ":"));
                    log.info("Workflow {} deleted", id);
                })
                .then();
    }

    public Mono<Workflow> requireWorkflow(UUID id) {
        return repo.find(id).switchIfEmpty(Mono.error(ApiException.notFound("Workflow " + id + " not found")));
    }

    public Mono<HookTarget> hookTarget(UUID id) {
        return repo.find(id).flatMap(w -> definition(w.id(), w.currentVersion()).map(def -> new HookTarget(w, def)));
    }

    /** Definitions are immutable per version, so they are cached for the life of the process. */
    public Mono<WorkflowDefinition> definition(UUID workflowId, int version) {
        WorkflowDefinition cached = definitions.get(key(workflowId, version));
        if (cached != null) {
            return Mono.just(cached);
        }
        return repo.definition(workflowId, version)
                .map(json -> {
                    try {
                        return mapper.treeToValue(json, WorkflowDefinition.class).withDefaults();
                    } catch (JsonProcessingException e) {
                        throw new IllegalStateException("Stored definition is unreadable", e);
                    }
                })
                .doOnNext(def -> definitions.put(key(workflowId, version), def));
    }

    public String webhookUrl(UUID id) {
        return baseUrl + "/hooks/" + id;
    }

    private WorkflowView view(Workflow w, JsonNode definition) {
        return new WorkflowView(w.id(), w.name(), w.currentVersion(), definition, webhookUrl(w.id()),
                w.createdAt(), w.updatedAt());
    }

    private JsonNode toJson(WorkflowDefinition def) {
        return mapper.valueToTree(def);
    }

    private static String key(UUID id, int version) {
        return id + ":" + version;
    }

    private static ApiException nameTaken(String name) {
        return ApiException.conflict("NAME_TAKEN", "A workflow named '" + name + "' already exists");
    }
}
