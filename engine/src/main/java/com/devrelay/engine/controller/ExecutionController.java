package com.devrelay.engine.controller;

import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.dto.CancelRequest;
import com.devrelay.engine.dto.ExecutionDetail;
import com.devrelay.engine.dto.StatsView;
import com.devrelay.engine.service.ExecutionService;
import com.devrelay.engine.service.ExecutionStateService;
import com.devrelay.engine.service.LiveStreamService;
import com.fasterxml.jackson.databind.JsonNode;
import java.time.Instant;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

@RestController
@RequestMapping("/api")
public class ExecutionController {

    private final ExecutionService executions;
    private final ExecutionStateService state;
    private final LiveStreamService streams;

    public ExecutionController(ExecutionService executions, ExecutionStateService state, LiveStreamService streams) {
        this.executions = executions;
        this.state = state;
        this.streams = streams;
    }

    @GetMapping("/executions")
    public Flux<Execution> list(@RequestParam(required = false) UUID workflowId,
                                @RequestParam(required = false) ExecutionStatus status,
                                @RequestParam(required = false) Integer limit,
                                @RequestParam(required = false) Instant before) {
        return executions.list(workflowId, status, before, limit);
    }

    @GetMapping("/executions/{id}")
    public Mono<ExecutionDetail> detail(@PathVariable UUID id) {
        return executions.detail(id);
    }

    @PostMapping("/executions/{id}/replay")
    public Mono<Execution> replay(@PathVariable UUID id) {
        return state.replay(id);
    }

    @PostMapping("/executions/{id}/cancel")
    public Mono<Execution> cancel(@PathVariable UUID id, @RequestBody(required = false) CancelRequest request) {
        boolean compensate = request != null && Boolean.TRUE.equals(request.compensate());
        return state.cancel(id, compensate);
    }

    @GetMapping(path = "/executions/{id}/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Flux<ServerSentEvent<JsonNode>> stream(@PathVariable UUID id,
                                                  @RequestHeader(value = "Last-Event-ID", required = false) String lastEventId) {
        return executions.find(id).thenMany(streams.executionStream(id, StreamIds.parse(lastEventId)));
    }

    @GetMapping("/stats")
    public Mono<StatsView> stats() {
        return executions.stats();
    }
}
