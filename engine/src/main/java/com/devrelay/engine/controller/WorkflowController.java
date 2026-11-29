package com.devrelay.engine.controller;

import com.devrelay.engine.dto.DefinitionRequest;
import com.devrelay.engine.dto.VersionView;
import com.devrelay.engine.dto.WorkflowCreated;
import com.devrelay.engine.dto.WorkflowSummary;
import com.devrelay.engine.dto.WorkflowView;
import com.devrelay.engine.service.LiveStreamService;
import com.devrelay.engine.service.WorkflowService;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api/workflows")
public class WorkflowController {

    private final WorkflowService workflows;
    private final LiveStreamService streams;

    public WorkflowController(WorkflowService workflows, LiveStreamService streams) {
        this.workflows = workflows;
        this.streams = streams;
    }

    @PostMapping
    public Mono<ResponseEntity<WorkflowCreated>> create(@RequestBody DefinitionRequest request) {
        return workflows.create(request.definition())
                .map(created -> ResponseEntity.status(HttpStatus.CREATED).body(created));
    }

    @PutMapping("/{id}")
    public Mono<WorkflowView> update(@PathVariable UUID id, @RequestBody DefinitionRequest request) {
        return workflows.update(id, request.definition());
    }

    @GetMapping
    public Flux<WorkflowSummary> list() {
        return workflows.list();
    }

    @GetMapping("/{id}")
    public Mono<WorkflowView> get(@PathVariable UUID id) {
        return workflows.get(id);
    }

    @DeleteMapping("/{id}")
    public Mono<ResponseEntity<Void>> delete(@PathVariable UUID id) {
        return workflows.delete(id).thenReturn(ResponseEntity.noContent().<Void>build());
    }

    @GetMapping("/{id}/versions")
    public Flux<VersionView> versions(@PathVariable UUID id) {
        return workflows.versions(id);
    }

    @GetMapping("/{id}/versions/{version}")
    public Mono<VersionView> version(@PathVariable UUID id, @PathVariable int version) {
        return workflows.version(id, version);
    }

    @GetMapping(path = "/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<JsonNode>> stream(@PathVariable UUID id,
                                                  @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return workflows.requireWorkflow(id).thenMany(streams.workflowStream(id, StreamIds.parse(lastEventId)));
    }
}
