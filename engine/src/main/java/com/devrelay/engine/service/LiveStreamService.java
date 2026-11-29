package com.devrelay.engine.service;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.domain.ExecutionEvent;
import com.devrelay.engine.domain.LiveEvent;
import com.devrelay.engine.repository.ExecutionRepository;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.LongFunction;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Service;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Sinks;

/**
 * Builds SSE streams: a snapshot (or a replay after Last-Event-ID), then live events from Redis, plus a
 * heartbeat. The live subscription starts before the snapshot is read, so nothing falls in between.
 */
@Service
public class LiveStreamService {

    private static final Duration READY_TIMEOUT = Duration.ofSeconds(10);

    private final ExecutionRepository repo;
    private final ExecutionService executions;
    private final LiveEventHub hub;
    private final ObjectMapper mapper;
    private final DevRelayProperties.Sse config;

    public LiveStreamService(ExecutionRepository repo, ExecutionService executions, LiveEventHub hub,
                             ObjectMapper mapper, DevRelayProperties props) {
        this.repo = repo;
        this.executions = executions;
        this.hub = hub;
        this.mapper = mapper;
        this.config = props.sse();
    }

    public Flux<ServerSentEvent<JsonNode>> executionStream(UUID executionId, Long lastEventId) {
        return stream(LiveEventHub.executionChannel(executionId), lastEventId,
                cursor -> executions.detail(executionId).flatMapMany(detail -> {
                    String id = String.valueOf(cursor);
                    Flux<ServerSentEvent<JsonNode>> head = Flux.just(sse(id, ExecutionEvent.EXECUTION_UPDATED, detail.execution()));
                    Flux<ServerSentEvent<JsonNode>> steps = Flux.fromIterable(detail.steps())
                            .map(s -> sse(id, ExecutionEvent.STEP_UPDATED, s.stepRun()));
                    Flux<ServerSentEvent<JsonNode>> attempts = Flux.fromIterable(detail.steps())
                            .flatMapIterable(s -> s.attempts())
                            .map(a -> sse(id, ExecutionEvent.ATTEMPT_RECORDED, a));
                    return Flux.concat(head, steps, attempts);
                }),
                after -> repo.eventsForExecution(executionId, after, config.replayLimit()));
    }

    public Flux<ServerSentEvent<JsonNode>> workflowStream(UUID workflowId, Long lastEventId) {
        return stream(LiveEventHub.workflowChannel(workflowId), lastEventId,
                cursor -> executions.list(workflowId, null, null, config.snapshotExecutions())
                        .map(e -> sse(String.valueOf(cursor), ExecutionEvent.EXECUTION_UPDATED, e)),
                after -> repo.eventsForWorkflow(workflowId, after, config.replayLimit()));
    }

    private Flux<ServerSentEvent<JsonNode>> stream(String channel, Long lastEventId,
                                                   LongFunction<Flux<ServerSentEvent<JsonNode>>> snapshot,
                                                   Function<Long, Flux<ExecutionEvent>> replay) {
        return Flux.defer(() -> {
            Sinks.Empty<Void> ready = Sinks.empty();
            Sinks.Many<LiveEvent> buffer = Sinks.many().unicast().onBackpressureBuffer();
            Disposable subscription = hub.subscribe(channel).subscribe(
                    event -> {
                        if (event == LiveEvent.READY) {
                            ready.tryEmitEmpty();
                        } else {
                            buffer.tryEmitNext(event);
                        }
                    },
                    buffer::tryEmitError);
            AtomicLong cursor = new AtomicLong(lastEventId == null ? 0 : lastEventId);

            Flux<ServerSentEvent<JsonNode>> head = lastEventId != null
                    ? replay.apply(lastEventId)
                            .doOnNext(ev -> cursor.accumulateAndGet(ev.id(), Math::max))
                            .map(ev -> sse(String.valueOf(ev.id()), ev.type(), ev.payload()))
                    : repo.maxEventId()
                            .doOnNext(cursor::set)
                            .flatMapMany(max -> snapshot.apply(max));

            Flux<ServerSentEvent<JsonNode>> live = buffer.asFlux()
                    .filter(ev -> ev.id() > cursor.get())
                    .doOnNext(ev -> cursor.accumulateAndGet(ev.id(), Math::max))
                    .map(ev -> sse(String.valueOf(ev.id()), ev.type(), ev.data()));

            Flux<ServerSentEvent<JsonNode>> heartbeat = Flux.interval(config.heartbeat(), config.heartbeat())
                    .map(i -> ServerSentEvent.<JsonNode>builder(mapper.createObjectNode().put("at", Instant.now().toString()))
                            .event(ExecutionEvent.HEARTBEAT)
                            .build());

            Flux<ServerSentEvent<JsonNode>> events = ready.asMono()
                    .timeout(READY_TIMEOUT)
                    .thenMany(Flux.concat(head, live));
            return Flux.merge(events, heartbeat).doFinally(signal -> subscription.dispose());
        });
    }

    private ServerSentEvent<JsonNode> sse(String id, String type, Object data) {
        JsonNode node = data instanceof JsonNode json ? json : mapper.valueToTree(data);
        return ServerSentEvent.<JsonNode>builder(node).id(id).event(type).build();
    }
}
