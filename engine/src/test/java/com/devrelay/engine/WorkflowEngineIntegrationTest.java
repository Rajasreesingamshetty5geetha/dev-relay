package com.devrelay.engine;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.equalTo;
import static com.github.tomakehurst.wiremock.client.WireMock.equalToJson;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static com.github.tomakehurst.wiremock.stubbing.Scenario.STARTED;
import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.engine.domain.AttemptOutcome;
import com.devrelay.engine.domain.ClaimedRun;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.domain.StepKind;
import com.devrelay.engine.domain.StepStatus;
import com.devrelay.engine.dto.ExecutionDetail;
import com.devrelay.engine.dto.ExecutionDetail.StepDetail;
import com.devrelay.engine.dto.HookAccepted;
import com.devrelay.engine.dto.WorkflowCreated;
import com.devrelay.engine.scheduler.StepScheduler;
import com.devrelay.engine.service.ExecutionStateService;
import com.fasterxml.jackson.databind.JsonNode;
import com.github.tomakehurst.wiremock.http.Fault;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.function.client.WebClient;
import reactor.core.publisher.Flux;

class WorkflowEngineIntegrationTest extends IntegrationTestSupport {

    @Autowired
    StepScheduler scheduler;

    @Autowired
    ExecutionStateService state;

    private static List<AttemptOutcome> outcomes(StepDetail step) {
        return step.attempts().stream().map(a -> a.outcome()).toList();
    }

    private static StepDetail forward(ExecutionDetail d, String stepId) {
        return d.steps().stream()
                .filter(s -> s.stepRun().kind() == StepKind.FORWARD && s.stepRun().stepId().equals(stepId))
                .reduce((a, b) -> b)
                .orElseThrow();
    }

    // ---------------------------------------------------------------- happy path

    @Test
    void happyPathRendersTemplatesAndRunsEveryStepInOrder() throws Exception {
        String secretName = "PAY_" + UUID.randomUUID().toString().substring(0, 6).toUpperCase();
        client.post().uri("/api/secrets").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("name", secretName, "value", "s3cr3t-value"))
                .exchange().expectStatus().isCreated()
                .expectBody().jsonPath("$.value").doesNotExist();

        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/charge"))
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withBody("{\"paymentId\":\"pay-1\",\"status\":\"CAPTURED\"}")));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/reserve"))
                .willReturn(aResponse().withStatus(201).withHeader("Content-Type", "application/json")
                        .withBody("{\"reservationId\":\"res-7\"}")));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/email")).willReturn(aResponse().withStatus(202)));

        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","trigger":{"type":"webhook","idempotencyKey":"$.orderId"},
                 "steps":[
                  {"id":"charge","method":"POST","url":"%s/charge",
                   "headers":{"Authorization":"Bearer {{secrets.%s}}"},
                   "body":{"orderId":"{{trigger.orderId}}","amount":"{{trigger.amount}}"},"expect":[201]},
                  {"id":"reserve","method":"POST","url":"%s/reserve",
                   "body":{"orderId":"{{trigger.orderId}}","paymentId":"{{steps.charge.body.paymentId}}",
                           "note":"exec {{execution.id}}"}},
                  {"id":"email","method":"POST","url":"%s/email",
                   "body":{"chargeStatus":"{{steps.charge.status}}","reservation":"{{steps.reserve.body.reservationId}}"}}
                 ]}""".formatted(uniqueName("happy"), target(), secretName, target(), target()));
        assertThat(wf.webhookUrl()).endsWith("/hooks/" + wf.id());

        UUID id = trigger(wf, "{\"orderId\":\"o-1\",\"amount\":42}");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);

        assertThat(receivedPaths()).containsExactly("/charge", "/reserve", "/email");
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/charge"))
                .withHeader("Authorization", equalTo("Bearer s3cr3t-value"))
                .withHeader("Idempotency-Key", equalTo(id + ":charge:FORWARD"))
                .withRequestBody(equalToJson("{\"orderId\":\"o-1\",\"amount\":42}")));
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/reserve"))
                .withRequestBody(equalToJson("{\"orderId\":\"o-1\",\"paymentId\":\"pay-1\",\"note\":\"exec " + id + "\"}")));
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/email"))
                .withRequestBody(equalToJson("{\"chargeStatus\":201,\"reservation\":\"res-7\"}")));

        assertThat(done.execution().finishedAt()).isNotNull();
        assertThat(done.steps()).hasSize(3).allSatisfy(s -> assertThat(s.stepRun().status()).isEqualTo(StepStatus.SUCCEEDED));
        StepDetail charge = forward(done, "charge");
        assertThat(charge.stepRun().output().at("/body/paymentId").asText()).isEqualTo("pay-1");
        JsonNode storedRequest = charge.attempts().get(0).request();
        assertThat(storedRequest.at("/headers/Authorization").asText()).isEqualTo("Bearer ******");
        assertThat(storedRequest.toString()).doesNotContain("s3cr3t-value");
        assertThat(done.events()).extracting(e -> e.type()).contains("execution.updated", "step.updated", "attempt.recorded");

        client.get().uri("/api/stats").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.executionsByStatus.SUCCEEDED").isNumber()
                .jsonPath("$.openCircuits").isArray();
        client.get().uri("/api/workflows").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$[?(@.id == '" + wf.id() + "')].executionsToday").isEqualTo(1);

        String metrics = rawClient.get().uri("/actuator/prometheus").exchange()
                .expectStatus().isOk()
                .expectBody(String.class).returnResult().getResponseBody();
        assertThat(metrics)
                .contains("devrelay_executions_total{", "status=\"SUCCEEDED\"")
                .contains("devrelay_attempts_total{", "outcome=\"SUCCESS\"")
                .contains("devrelay_retry_backlog")
                .contains("devrelay_scheduling_delay_seconds_count")
                .contains("devrelay_webhook_latency_seconds_count")
                .contains("devrelay_circuit_open{");
    }

    // ---------------------------------------------------------------- retries

    @Test
    void retriesThenSucceeds() throws Exception {
        String scenario = "flaky-" + prefix;
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/flaky")).inScenario(scenario).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(500)).willSetStateTo("second"));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/flaky")).inScenario(scenario).whenScenarioStateIs("second")
                .willReturn(aResponse().withFault(Fault.CONNECTION_RESET_BY_PEER)).willSetStateTo("third"));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/flaky")).inScenario(scenario).whenScenarioStateIs("third")
                .willReturn(aResponse().withStatus(201).withBody("{\"ok\":true}")));

        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"flaky","method":"POST","url":"%s/flaky",
                  "retry":{"maxAttempts":4,"backoff":"EXPONENTIAL","initialMs":50,"maxMs":200,"jitter":false}}]}"""
                .formatted(uniqueName("retry"), target()));

        UUID id = trigger(wf, "{\"n\":1}");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);

        StepDetail step = forward(done, "flaky");
        assertThat(outcomes(step)).containsExactly(AttemptOutcome.RETRYABLE, AttemptOutcome.RETRYABLE, AttemptOutcome.SUCCESS);
        assertThat(step.attempts()).extracting(a -> a.attemptNo()).containsExactly(1, 2, 3);
        assertThat(step.attempts().get(0).responseStatus()).isEqualTo(500);
        assertThat(step.stepRun().attempt()).isEqualTo(3);
        assertThat(received("/flaky")).hasSize(3);
    }

    @Test
    void exhaustedRetriesCompensateCompletedStepsInReverseOrder() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/a")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"id\":\"A1\"}")));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/b")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"id\":\"B1\"}")));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/c")).willReturn(aResponse().withStatus(503)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/a-undo")).willReturn(aResponse().withStatus(200)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/b-undo")).willReturn(aResponse().withStatus(200)));

        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[
                  {"id":"a","method":"POST","url":"%2$s/a",
                   "compensate":{"method":"POST","url":"%2$s/a-undo","body":{"id":"{{steps.a.body.id}}"}}},
                  {"id":"b","method":"POST","url":"%2$s/b",
                   "compensate":{"method":"POST","url":"%2$s/b-undo","body":{"id":"{{steps.b.body.id}}"}}},
                  {"id":"c","method":"POST","url":"%2$s/c",
                   "retry":{"maxAttempts":2,"initialMs":50,"maxMs":50,"jitter":false}},
                  {"id":"d","method":"POST","url":"%2$s/d"}
                 ]}""".formatted(uniqueName("compensate"), target()));

        UUID id = trigger(wf, "{\"order\":\"x\"}");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.FAILED);

        assertThat(receivedPaths()).containsExactly("/a", "/b", "/c", "/c", "/b-undo", "/a-undo");
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/a-undo"))
                .withHeader("Idempotency-Key", equalTo(id + ":a:COMPENSATE"))
                .withRequestBody(equalToJson("{\"id\":\"A1\"}")));
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/b-undo"))
                .withRequestBody(equalToJson("{\"id\":\"B1\"}")));

        assertThat(done.execution().error()).contains("'c'");
        assertThat(forward(done, "c").stepRun().status()).isEqualTo(StepStatus.FAILED);
        assertThat(outcomes(forward(done, "c"))).containsExactly(AttemptOutcome.RETRYABLE, AttemptOutcome.RETRYABLE);
        assertThat(forward(done, "d").stepRun().status()).isEqualTo(StepStatus.SKIPPED);
        List<StepDetail> compensations = done.steps().stream()
                .filter(s -> s.stepRun().kind() == StepKind.COMPENSATE).toList();
        assertThat(compensations).hasSize(2)
                .allSatisfy(s -> assertThat(s.stepRun().status()).isEqualTo(StepStatus.SUCCEEDED));
    }

    @Test
    void failedCompensationNeedsAttention() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/a")).willReturn(aResponse().withStatus(200)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/a-undo")).willReturn(aResponse().withStatus(400)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/b")).willReturn(aResponse().withStatus(422)));

        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[
                  {"id":"a","method":"POST","url":"%2$s/a","compensate":{"method":"POST","url":"%2$s/a-undo"}},
                  {"id":"b","method":"POST","url":"%2$s/b"}]}""".formatted(uniqueName("attention"), target()));

        UUID id = trigger(wf, "{}");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.NEEDS_ATTENTION);
        assertThat(done.execution().error()).contains("Compensation of step 'a'");
        assertThat(receivedPaths()).containsExactly("/a", "/b", "/a-undo");
    }

    @Test
    void nonCriticalFailureDoesNotStopTheWorkflow() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/optional")).willReturn(aResponse().withStatus(404)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/next")).willReturn(aResponse().withStatus(200)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[
                  {"id":"optional","method":"POST","url":"%2$s/optional","critical":false},
                  {"id":"next","method":"POST","url":"%2$s/next","body":{"prev":"{{steps.optional.status}}"}}]}"""
                .formatted(uniqueName("noncritical"), target()));

        UUID id = trigger(wf, "{}");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);
        assertThat(forward(done, "optional").stepRun().status()).isEqualTo(StepStatus.FAILED);
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/next")).withRequestBody(equalToJson("{\"prev\":404}")));
    }

    // ---------------------------------------------------------------- intake

    @Test
    void duplicateWebhooksCreateOneExecution() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/ok")).willReturn(aResponse().withStatus(200)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","trigger":{"type":"webhook","idempotencyKey":"$.orderId"},
                 "steps":[{"id":"ok","method":"POST","url":"%s/ok"}]}""".formatted(uniqueName("dup"), target()));

        HookAccepted first = sendHook(wf, "{\"orderId\":\"dup-1\",\"n\":1}").getResponseBody();
        var second = sendHook(wf, "{\"orderId\":\"dup-1\",\"n\":2}");
        assertThat(first.duplicate()).isFalse();
        assertThat(second.getStatus().value()).isEqualTo(200);
        assertThat(second.getResponseBody().duplicate()).isTrue();
        assertThat(second.getResponseBody().executionId()).isEqualTo(first.executionId());

        // concurrent deliveries of the same event: exactly one wins
        byte[] body = "{\"orderId\":\"dup-2\"}".getBytes(StandardCharsets.UTF_8);
        String signature = sign(wf.webhookSecret(), body);
        WebClient web = WebClient.create("http://localhost:" + port);
        List<ResponseEntity<HookAccepted>> results = Flux.range(0, 10)
                .flatMap(i -> web.post().uri("/hooks/" + wf.id())
                        .contentType(MediaType.APPLICATION_JSON)
                        .header("X-DevRelay-Signature", signature)
                        .bodyValue(body)
                        .retrieve()
                        .toEntity(HookAccepted.class))
                .collectList()
                .block(Duration.ofSeconds(30));
        assertThat(results).hasSize(10);
        assertThat(results).filteredOn(r -> !r.getBody().duplicate()).hasSize(1)
                .allSatisfy(r -> assertThat(r.getStatusCode().value()).isEqualTo(202));
        assertThat(results).extracting(r -> r.getBody().executionId()).containsOnly(results.get(0).getBody().executionId());

        // the Idempotency-Key header overrides the body key
        HookAccepted keyed = rawClient.post().uri("/hooks/" + wf.id())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-DevRelay-Signature", sign(wf.webhookSecret(), body))
                .header("Idempotency-Key", "explicit-key")
                .bodyValue(body)
                .exchange().expectStatus().isAccepted()
                .expectBody(HookAccepted.class).returnResult().getResponseBody();
        assertThat(keyed.executionId()).isNotEqualTo(results.get(0).getBody().executionId());

        client.get().uri("/api/executions?workflowId=" + wf.id())
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(3);
    }

    @Test
    void badSignatureIsRejected() throws Exception {
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"ok","method":"POST","url":"%s/ok"}]}""".formatted(uniqueName("sig"), target()));
        byte[] body = "{\"x\":1}".getBytes(StandardCharsets.UTF_8);

        rawClient.post().uri("/hooks/" + wf.id()).contentType(MediaType.APPLICATION_JSON)
                .header("X-DevRelay-Signature", sign("wrong-secret", body))
                .bodyValue(body)
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("BAD_SIGNATURE");
        rawClient.post().uri("/hooks/" + wf.id()).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(body)
                .exchange().expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("BAD_SIGNATURE");
        rawClient.post().uri("/hooks/" + wf.id()).contentType(MediaType.APPLICATION_JSON)
                .header("X-DevRelay-Signature", sign(wf.webhookSecret(), body))
                .bodyValue("{\"x\":2}".getBytes(StandardCharsets.UTF_8))
                .exchange().expectStatus().isUnauthorized();

        client.get().uri("/api/executions?workflowId=" + wf.id())
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(0);
    }

    @Test
    void apiKeyAndDefinitionValidationAreEnforced() throws Exception {
        rawClient.get().uri("/api/workflows").exchange()
                .expectStatus().isUnauthorized()
                .expectBody().jsonPath("$.code").isEqualTo("UNAUTHORIZED");
        rawClient.get().uri("/api/workflows").header("X-Api-Key", "wrong").exchange().expectStatus().isUnauthorized();

        JsonNode bad = mapper.readTree("""
                {"name":"bad","steps":[{"id":"a","method":"POST","url":"http://h/a","body":{"x":"{{steps.b.body.id}}"}},
                                       {"id":"b","method":"POST","url":"http://h/b"}]}""");
        client.post().uri("/api/workflows").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("definition", bad))
                .exchange().expectStatus().isBadRequest()
                .expectBody()
                .jsonPath("$.code").isEqualTo("INVALID_DEFINITION")
                .jsonPath("$.field").isEqualTo("steps[0].body");

        String name = uniqueName("versioned");
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"a","method":"POST","url":"http://h/a"}]}""".formatted(name));
        client.post().uri("/api/workflows").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("definition", mapper.readTree("""
                        {"name":"%s","steps":[{"id":"a","method":"POST","url":"http://h/a"}]}""".formatted(name))))
                .exchange().expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("NAME_TAKEN");
        client.put().uri("/api/workflows/" + wf.id()).contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("definition", mapper.readTree("""
                        {"name":"%s","steps":[{"id":"a","method":"POST","url":"http://h/a"},
                                              {"id":"b","method":"GET","url":"http://h/b"}]}""".formatted(name))))
                .exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.version").isEqualTo(2);
        client.get().uri("/api/workflows/" + wf.id()).exchange().expectStatus().isOk()
                .expectBody()
                .jsonPath("$.version").isEqualTo(2)
                .jsonPath("$.definition.steps.length()").isEqualTo(2)
                .jsonPath("$.webhookSecret").doesNotExist();
        client.get().uri("/api/workflows/" + wf.id() + "/versions").exchange().expectStatus().isOk()
                .expectBody().jsonPath("$.length()").isEqualTo(2);
    }

    // ---------------------------------------------------------------- restart safety

    @Test
    void anotherSchedulerResumesARetryAfterTheFirstStops() throws Exception {
        String scenario = "restart-" + prefix;
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/step")).inScenario(scenario).whenScenarioStateIs(STARTED)
                .willReturn(aResponse().withStatus(500)).willSetStateTo("ok"));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/step")).inScenario(scenario).whenScenarioStateIs("ok")
                .willReturn(aResponse().withStatus(201)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"step","method":"POST","url":"%s/step",
                  "retry":{"maxAttempts":3,"backoff":"FIXED","initialMs":1500,"maxMs":1500,"jitter":false}}]}"""
                .formatted(uniqueName("restart"), target()));

        UUID id = trigger(wf, "{}");
        await(id, d -> !d.steps().isEmpty() && d.steps().get(0).stepRun().status() == StepStatus.RETRY_SCHEDULED,
                "a scheduled retry");

        scheduler.stop().block(Duration.ofSeconds(15));
        StepScheduler replacement = scheduler.withInstanceId("engine-replacement");
        try {
            Thread.sleep(2500);
            assertThat(received("/step")).hasSize(1);
            assertThat(detail(id).execution().status()).isEqualTo(ExecutionStatus.RUNNING);

            replacement.start();
            ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);
            Thread.sleep(500);
            assertThat(received("/step")).hasSize(2);
            assertThat(outcomes(done.steps().get(0))).containsExactly(AttemptOutcome.RETRYABLE, AttemptOutcome.SUCCESS);
        } finally {
            replacement.stop().block(Duration.ofSeconds(15));
            scheduler.start();
        }
    }

    @Test
    void runsClaimedByADeadInstanceAreRecoveredAfterTheLeaseExpires() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/once")).willReturn(aResponse().withStatus(200)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"once","method":"POST","url":"%s/once"}]}"""
                .formatted(uniqueName("lease"), target()));

        scheduler.stop().block(Duration.ofSeconds(15));
        UUID id;
        try {
            id = trigger(wf, "{}");
            List<ClaimedRun> stolen = state.claimDue(50, "engine-dead", Duration.ofSeconds(1)).collectList()
                    .block(Duration.ofSeconds(10));
            assertThat(stolen).extracting(c -> c.run().executionId()).contains(id);
        } finally {
            scheduler.start();
        }
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);
        assertThat(received("/once")).hasSize(1);
        List<StepDetail> steps = done.steps();
        assertThat(steps).hasSize(1);
        assertThat(outcomes(steps.get(0))).containsExactly(AttemptOutcome.UNKNOWN, AttemptOutcome.SUCCESS);
        assertThat(steps.get(0).attempts().get(0).error()).isEqualTo("LEASE_EXPIRED");
    }

    // ---------------------------------------------------------------- replay and cancel

    @Test
    void replayResumesAtTheFailedStepWithoutRepeatingEarlierSteps() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/s1")).willReturn(aResponse().withStatus(201)
                .withHeader("Content-Type", "application/json").withBody("{\"token\":\"t-1\"}")));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/s2")).willReturn(aResponse().withStatus(400)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/s3")).willReturn(aResponse().withStatus(200)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[
                  {"id":"s1","method":"POST","url":"%2$s/s1"},
                  {"id":"s2","method":"POST","url":"%2$s/s2","body":{"token":"{{steps.s1.body.token}}"}},
                  {"id":"s3","method":"POST","url":"%2$s/s3","body":{"token":"{{steps.s1.body.token}}"}}]}"""
                .formatted(uniqueName("replay"), target()));

        UUID id = trigger(wf, "{}");
        ExecutionDetail failed = awaitStatus(id, ExecutionStatus.FAILED);
        assertThat(forward(failed, "s2").stepRun().status()).isEqualTo(StepStatus.FAILED);
        assertThat(forward(failed, "s3").stepRun().status()).isEqualTo(StepStatus.SKIPPED);

        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/s2")).willReturn(aResponse().withStatus(200)));
        client.post().uri("/api/executions/" + id + "/replay").exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.status").isEqualTo("RUNNING");
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.SUCCEEDED);

        assertThat(receivedPaths()).containsExactly("/s1", "/s2", "/s2", "/s3");
        WIREMOCK.verify(1, postRequestedFor(urlEqualTo(prefix + "/s3")).withRequestBody(equalToJson("{\"token\":\"t-1\"}")));
        StepDetail replayed = forward(done, "s2");
        assertThat(replayed.stepRun().status()).isEqualTo(StepStatus.SUCCEEDED);
        assertThat(replayed.attempts()).hasSize(1);
        assertThat(replayed.attempts().get(0).attemptNo()).isEqualTo(1);

        client.post().uri("/api/executions/" + id + "/replay").exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("NOT_REPLAYABLE");
    }

    @Test
    void cancelWithCompensationUndoesCompletedSteps() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/first")).willReturn(aResponse().withStatus(200)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/first-undo")).willReturn(aResponse().withStatus(200)));
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/slow")).willReturn(aResponse().withStatus(503)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[
                  {"id":"first","method":"POST","url":"%2$s/first","compensate":{"method":"POST","url":"%2$s/first-undo"}},
                  {"id":"slow","method":"POST","url":"%2$s/slow",
                   "retry":{"maxAttempts":5,"backoff":"FIXED","initialMs":5000,"maxMs":5000,"jitter":false}}]}"""
                .formatted(uniqueName("cancel"), target()));

        UUID id = trigger(wf, "{}");
        await(id, d -> d.steps().stream().anyMatch(s -> s.stepRun().stepId().equals("slow")
                && s.stepRun().status() == StepStatus.RETRY_SCHEDULED), "a waiting retry");

        client.post().uri("/api/executions/" + id + "/cancel").contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("compensate", true))
                .exchange().expectStatus().isOk();
        ExecutionDetail done = awaitStatus(id, ExecutionStatus.CANCELLED);
        assertThat(receivedPaths()).containsExactly("/first", "/slow", "/first-undo");
        assertThat(forward(done, "slow").stepRun().status()).isEqualTo(StepStatus.SKIPPED);

        client.post().uri("/api/executions/" + id + "/cancel").exchange()
                .expectStatus().isEqualTo(409)
                .expectBody().jsonPath("$.code").isEqualTo("NOT_CANCELLABLE");
    }

    // ---------------------------------------------------------------- live updates

    @Test
    void executionStreamSendsSnapshotThenLiveEventsAndSupportsLastEventId() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/slow")).willReturn(aResponse().withStatus(200).withFixedDelay(1500)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%1$s","steps":[{"id":"slow","method":"POST","url":"%2$s/slow"},
                                        {"id":"after","method":"POST","url":"%2$s/slow"}]}"""
                .formatted(uniqueName("stream"), target()));
        UUID id = trigger(wf, "{}");

        WebClient web = WebClient.create("http://localhost:" + port);
        ParameterizedTypeReference<ServerSentEvent<JsonNode>> type = new ParameterizedTypeReference<>() { };
        List<ServerSentEvent<JsonNode>> events = web.get()
                .uri("/api/executions/" + id + "/stream?apiKey=" + API_KEY)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .bodyToFlux(type)
                .takeUntil(e -> "execution.updated".equals(e.event()) && "SUCCEEDED".equals(e.data().path("status").asText()))
                .collectList()
                .block(Duration.ofSeconds(30));

        assertThat(events).isNotEmpty();
        assertThat(events.get(0).event()).isEqualTo("execution.updated");
        assertThat(events).extracting(ServerSentEvent::event).contains("step.updated", "attempt.recorded");
        assertThat(events.get(events.size() - 1).data().path("status").asText()).isEqualTo("SUCCEEDED");

        ExecutionDetail done = detail(id);
        long firstEventId = done.events().get(0).id();
        List<ServerSentEvent<JsonNode>> replayed = web.get()
                .uri("/api/executions/" + id + "/stream")
                .header("X-Api-Key", API_KEY)
                .header("Last-Event-ID", String.valueOf(firstEventId))
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .bodyToFlux(type)
                .take(done.events().size() - 1)
                .collectList()
                .block(Duration.ofSeconds(10));
        assertThat(replayed).extracting(e -> Long.parseLong(e.id()))
                .isSorted()
                .allSatisfy(eventId -> assertThat(eventId).isGreaterThan(firstEventId));
        assertThat(replayed.get(replayed.size() - 1).data().path("status").asText()).isEqualTo("SUCCEEDED");
    }

    @Test
    void workflowStreamDeliversNewExecutions() throws Exception {
        WIREMOCK.stubFor(post(urlEqualTo(prefix + "/ok")).willReturn(aResponse().withStatus(200)));
        WorkflowCreated wf = createWorkflow("""
                {"name":"%s","steps":[{"id":"ok","method":"POST","url":"%s/ok"}]}"""
                .formatted(uniqueName("wfstream"), target()));

        WebClient web = WebClient.create("http://localhost:" + port);
        ParameterizedTypeReference<ServerSentEvent<JsonNode>> type = new ParameterizedTypeReference<>() { };
        Flux<ServerSentEvent<JsonNode>> stream = web.get()
                .uri("/api/workflows/" + wf.id() + "/stream?apiKey=" + API_KEY)
                .accept(MediaType.TEXT_EVENT_STREAM)
                .retrieve()
                .bodyToFlux(type)
                .filter(e -> "execution.updated".equals(e.event()))
                .takeUntil(e -> "SUCCEEDED".equals(e.data().path("status").asText()))
                .cache();
        stream.subscribe();
        Thread.sleep(1000);

        UUID id = trigger(wf, "{}");
        List<ServerSentEvent<JsonNode>> events = stream.collectList().block(Duration.ofSeconds(30));
        assertThat(events).isNotEmpty();
        assertThat(events).allSatisfy(e -> assertThat(e.data().path("id").asText()).isEqualTo(id.toString()));
        assertThat(events).extracting(e -> e.data().path("status").asText()).contains("PENDING", "RUNNING", "SUCCEEDED");
    }
}
