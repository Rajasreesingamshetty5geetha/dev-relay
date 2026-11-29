package com.devrelay.engine.executor;

import com.devrelay.engine.domain.Attempt;
import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.ClaimedRun;
import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.domain.StepKind;
import com.devrelay.engine.domain.StepRun;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.domain.WorkflowDefinition.CallSpec;
import com.devrelay.engine.domain.WorkflowDefinition.Step;
import com.devrelay.engine.exception.TemplateException;
import com.devrelay.engine.executor.CallResult.Failure;
import com.devrelay.engine.executor.TemplateRenderer.Context;
import com.devrelay.engine.executor.TemplateRenderer.RenderedCall;
import com.devrelay.engine.repository.ExecutionRepository;
import com.devrelay.engine.service.ExecutionStateService;
import com.devrelay.engine.service.SecretService;
import com.devrelay.engine.service.WorkflowService;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import io.micrometer.core.instrument.MeterRegistry;
import io.netty.channel.ConnectTimeoutException;
import java.net.ConnectException;
import java.net.URI;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeoutException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.function.client.WebClient;
import org.springframework.web.reactive.function.client.WebClientRequestException;
import org.springframework.web.util.UriComponentsBuilder;
import reactor.core.publisher.Mono;
import reactor.netty.http.client.PrematureCloseException;

/** Executes one claimed step run: render, call, classify, and hand the outcome to the state service. */
@Component
public class StepExecutor {

    private static final Logger log = LoggerFactory.getLogger(StepExecutor.class);
    private static final int STORED_BODY_CHARS = 4096;
    private static final long BULKHEAD_RETRY_MS = 250;

    private final ExecutionRepository executions;
    private final WorkflowService workflows;
    private final SecretService secrets;
    private final ExecutionStateService state;
    private final TemplateRenderer renderer;
    private final HostGuard hostGuard;
    private final WebClient webClient;
    private final ObjectMapper mapper;
    private final MeterRegistry meters;

    public StepExecutor(ExecutionRepository executions, WorkflowService workflows, SecretService secrets,
                        ExecutionStateService state, TemplateRenderer renderer, HostGuard hostGuard,
                        WebClient outboundWebClient, ObjectMapper mapper, MeterRegistry meters) {
        this.executions = executions;
        this.workflows = workflows;
        this.secrets = secrets;
        this.state = state;
        this.renderer = renderer;
        this.hostGuard = hostGuard;
        this.webClient = outboundWebClient;
        this.mapper = mapper;
        this.meters = meters;
    }

    public Mono<Void> execute(ClaimedRun claimed) {
        StepRun run = claimed.run();
        return executions.find(run.executionId())
                .flatMap(exec -> workflows.definition(exec.workflowId(), exec.version())
                        .flatMap(def -> dispatch(claimed, exec, def)))
                .onErrorResume(e -> {
                    log.error("Execution {} step {}: unexpected failure; the lease will expire and the run will be retried",
                            run.executionId(), run.stepId(), e);
                    return Mono.empty();
                })
                .then();
    }

    private Mono<Void> dispatch(ClaimedRun claimed, Execution exec, WorkflowDefinition def) {
        StepRun run = claimed.run();
        if (run.stepIndex() >= def.steps().size()) {
            return state.skipClaimed(claimed, def);
        }
        if (run.kind() == StepKind.FORWARD) {
            if (exec.status() == ExecutionStatus.PENDING) {
                return state.startExecution(exec.id()).flatMap(started -> started.status() == ExecutionStatus.RUNNING
                        ? attempt(claimed, started, def)
                        : state.skipClaimed(claimed, def));
            }
            return exec.status() == ExecutionStatus.RUNNING ? attempt(claimed, exec, def) : state.skipClaimed(claimed, def);
        }
        return exec.status() == ExecutionStatus.COMPENSATING ? attempt(claimed, exec, def) : state.skipClaimed(claimed, def);
    }

    private Mono<Void> attempt(ClaimedRun claimed, Execution exec, WorkflowDefinition def) {
        StepRun run = claimed.run();
        Step step = def.step(run.stepIndex());
        CallSpec call = run.kind() == StepKind.FORWARD ? step.forwardCall() : step.compensationCall();
        if (run.attempt() > call.retry().maxAttempts()) {
            return state.recordOutcome(claimed, def, null,
                    Decision.fail("No attempts left (" + call.retry().maxAttempts() + " used)", null));
        }
        Mono<Boolean> blocked = !call.safeToRetry() && run.attempt() > 1
                ? executions.lastAttemptOutcome(run.id()).map(o -> o == AttemptOutcome.UNKNOWN).defaultIfEmpty(false)
                : Mono.just(false);
        return blocked.flatMap(isBlocked -> isBlocked
                ? state.recordOutcome(claimed, def, null,
                        Decision.fail("Previous attempt has an unknown outcome and the step is not safe to retry", null))
                : call(claimed, exec, def, call));
    }

    private Mono<Void> call(ClaimedRun claimed, Execution exec, WorkflowDefinition def, CallSpec call) {
        StepRun run = claimed.run();
        return executions.stepOutputs(exec.id())
                .zipWith(secrets.resolve(TemplateRenderer.secretNames(call)))
                .flatMap(t -> {
                    Context ctx = new Context(exec.id(), exec.input(), t.getT1(), t.getT2());
                    Instant startedAt = Instant.now();
                    RenderedCall rendered;
                    RenderedCall masked;
                    URI uri;
                    try {
                        rendered = renderer.render(call, ctx, false);
                        masked = renderer.render(call, ctx, true);
                        uri = UriComponentsBuilder.fromHttpUrl(rendered.url()).encode().build().toUri();
                    } catch (TemplateException | IllegalArgumentException e) {
                        String error = "Could not build the request: " + e.getMessage();
                        Attempt attempt = attempt(run, null, null, error, AttemptOutcome.FINAL, 0, startedAt);
                        count(AttemptOutcome.FINAL);
                        return state.recordOutcome(claimed, def, attempt, Decision.fail(error, null));
                    }
                    String idempotencyKey = exec.id() + ":" + run.stepId() + ":" + run.kind().name();
                    long t0 = System.nanoTime();
                    return hostGuard.call(HostGuard.hostKey(uri), send(uri, rendered, call, idempotencyKey))
                            .flatMap(result -> {
                                int durationMs = (int) Duration.ofNanos(System.nanoTime() - t0).toMillis();
                                return settle(claimed, def, call, masked, idempotencyKey, result, durationMs, startedAt);
                            });
                });
    }

    private Mono<Void> settle(ClaimedRun claimed, WorkflowDefinition def, CallSpec call, RenderedCall masked,
                              String idempotencyKey, CallResult result, int durationMs, Instant startedAt) {
        StepRun run = claimed.run();
        JsonNode request = requestJson(masked, idempotencyKey);
        if (result.failure() == Failure.BULKHEAD_FULL) {
            log.debug("Execution {} step {}: bulkhead full, retrying shortly", run.executionId(), run.stepId());
            return state.recordOutcome(claimed, def, null, Decision.retry(BULKHEAD_RETRY_MS, true, "BULKHEAD_FULL"));
        }
        if (result.failure() == Failure.CIRCUIT_OPEN) {
            long delay = Math.max(0, Duration.between(Instant.now(), result.retryAt()).toMillis());
            log.info("Execution {} step {}: circuit open, rescheduled in {} ms", run.executionId(), run.stepId(), delay);
            Attempt attempt = attempt(run, request, null, "CIRCUIT_OPEN", AttemptOutcome.RETRYABLE, 0, startedAt);
            count(AttemptOutcome.RETRYABLE);
            return state.recordOutcome(claimed, def, attempt, Decision.retry(delay, true, "CIRCUIT_OPEN"));
        }
        OutcomeRules.Classification c = OutcomeRules.classify(result, call);
        JsonNode output = result.status() == null ? null : output(result);
        Decision decision = OutcomeRules.decide(c, run.attempt(), call, output, ThreadLocalRandom.current().nextDouble());
        Attempt attempt = new Attempt(null, run.id(), run.attempt(), request, result.status(),
                truncate(result.body()), c.error(), c.outcome(), durationMs, startedAt);
        count(c.outcome());
        log.info("Execution {} step {} ({}) attempt {} -> {} {}", run.executionId(), run.stepId(), run.kind(),
                run.attempt(), c.outcome(), c.error() == null ? "" : c.error());
        return state.recordOutcome(claimed, def, attempt, decision);
    }

    private Mono<CallResult> send(URI uri, RenderedCall rendered, CallSpec call, String idempotencyKey) {
        return Mono.defer(() -> {
            WebClient.RequestBodySpec spec = webClient.method(HttpMethod.valueOf(rendered.method()))
                    .uri(uri)
                    .headers(h -> {
                        rendered.headers().forEach(h::set);
                        h.set("Idempotency-Key", idempotencyKey);
                    });
            WebClient.RequestHeadersSpec<?> ready = spec;
            if (rendered.body() != null) {
                byte[] bytes;
                try {
                    bytes = mapper.writeValueAsBytes(rendered.body());
                } catch (JsonProcessingException e) {
                    return Mono.just(CallResult.failure(Failure.OTHER, "Body could not be serialised"));
                }
                if (rendered.headers().keySet().stream().noneMatch(k -> k.equalsIgnoreCase(HttpHeaders.CONTENT_TYPE))) {
                    spec = spec.contentType(MediaType.APPLICATION_JSON);
                }
                ready = spec.bodyValue(bytes);
            }
            return ready.exchangeToMono(response -> response.bodyToMono(String.class)
                            .defaultIfEmpty("")
                            .map(body -> CallResult.response(response.statusCode().value(), body,
                                    response.headers().asHttpHeaders().getFirst(HttpHeaders.RETRY_AFTER))))
                    .timeout(Duration.ofMillis(call.timeoutMs()))
                    .onErrorResume(e -> Mono.just(failure(e, call.timeoutMs())));
        });
    }

    static CallResult failure(Throwable e, int timeoutMs) {
        if (e instanceof TimeoutException) {
            return CallResult.failure(Failure.TIMEOUT, "Timed out after " + timeoutMs + " ms");
        }
        if (has(e, DataBufferLimitException.class)) {
            return CallResult.failure(Failure.RESPONSE_TOO_LARGE, "Response body too large");
        }
        if (has(e, PrematureCloseException.class)) {
            return CallResult.failure(Failure.CLOSED_AFTER_SEND, "Connection closed before the response arrived");
        }
        if (has(e, ConnectException.class) || has(e, ConnectTimeoutException.class) || has(e, UnknownHostException.class)) {
            return CallResult.failure(Failure.CONNECT, "Connection failed: " + rootMessage(e));
        }
        if (e instanceof WebClientRequestException) {
            return CallResult.failure(Failure.CLOSED_AFTER_SEND, "Request failed: " + rootMessage(e));
        }
        return CallResult.failure(Failure.OTHER, rootMessage(e));
    }

    private static boolean has(Throwable e, Class<? extends Throwable> type) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (type.isInstance(t)) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }

    private static String rootMessage(Throwable e) {
        Throwable t = e;
        while (t.getCause() != null && t.getCause() != t) {
            t = t.getCause();
        }
        return t.getClass().getSimpleName() + (t.getMessage() == null ? "" : ": " + t.getMessage());
    }

    private JsonNode output(CallResult result) {
        ObjectNode out = mapper.createObjectNode();
        out.put("status", result.status());
        String body = result.body();
        JsonNode parsed;
        if (body == null || body.isEmpty()) {
            parsed = NullNode.getInstance();
        } else {
            try {
                parsed = mapper.readTree(body);
            } catch (JsonProcessingException e) {
                parsed = TextNode.valueOf(body);
            }
        }
        out.set("body", parsed);
        return out;
    }

    private JsonNode requestJson(RenderedCall masked, String idempotencyKey) {
        ObjectNode request = mapper.createObjectNode();
        request.put("method", masked.method());
        request.put("url", masked.url());
        ObjectNode headers = request.putObject("headers");
        for (Map.Entry<String, String> h : masked.headers().entrySet()) {
            headers.put(h.getKey(), h.getValue());
        }
        headers.put("Idempotency-Key", idempotencyKey);
        if (masked.body() != null) {
            request.set("body", masked.body());
        }
        return request;
    }

    private static Attempt attempt(StepRun run, JsonNode request, Integer status, String error, AttemptOutcome outcome,
                                   int durationMs, Instant startedAt) {
        return new Attempt(null, run.id(), run.attempt(), request, status, null, error, outcome, durationMs, startedAt);
    }

    private static String truncate(String body) {
        if (body == null) {
            return null;
        }
        return body.length() <= STORED_BODY_CHARS ? body : body.substring(0, STORED_BODY_CHARS);
    }

    private void count(AttemptOutcome outcome) {
        meters.counter("devrelay.attempts", "outcome", outcome.name()).increment();
    }
}
