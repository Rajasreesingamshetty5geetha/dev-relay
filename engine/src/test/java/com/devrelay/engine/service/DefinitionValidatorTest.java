package com.devrelay.engine.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.domain.WorkflowDefinition.Backoff;
import com.devrelay.engine.domain.WorkflowDefinition.Step;
import com.devrelay.engine.exception.ApiException;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import java.util.List;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.junit.jupiter.api.Test;

class DefinitionValidatorTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final DefinitionValidator validator = new DefinitionValidator(mapper, new DevRelayProperties(
            "k", "http://localhost:8098", List.of(), new DevRelayProperties.Crypto(null),
            new DevRelayProperties.Scheduler(true, 500, 50, 200, Duration.ofSeconds(30), 5000, null, Duration.ofSeconds(5)),
            new DevRelayProperties.Http(10, 10, 1000, 1000, 1024),
            new DevRelayProperties.Resilience(50, 10, 5, Duration.ofSeconds(5), 1, 10),
            new DevRelayProperties.Limits(20, 25000, 10, 3600000),
            new DevRelayProperties.Sse(Duration.ofSeconds(15), 100, 10)));

    private WorkflowDefinition parse(String json) throws Exception {
        return validator.parse(mapper.readTree(json));
    }

    private static void assertInvalid(ThrowingCallable call, String field) {
        assertThatThrownBy(call)
                .isInstanceOfSatisfying(ApiException.class, e -> {
                    assertThat(e.getCode()).isEqualTo("INVALID_DEFINITION");
                    assertThat(e.getField()).isEqualTo(field);
                });
    }

    @Test
    void contractExampleIsValidAndDefaultsAreApplied() throws Exception {
        WorkflowDefinition def = parse("""
                {"name":"order-processing","trigger":{"type":"webhook","idempotencyKey":"$.orderId"},
                 "steps":[{"id":"payment","method":"post","url":"http://localhost:8099/payments/charge",
                   "headers":{"Authorization":"Bearer {{secrets.PAYMENT_KEY}}"},
                   "body":{"orderId":"{{trigger.orderId}}","amount":"{{trigger.amount}}"},
                   "timeoutMs":3000,"expect":[200,201],
                   "retry":{"maxAttempts":4,"backoff":"EXPONENTIAL","initialMs":2000,"maxMs":15000,"jitter":true},
                   "safeToRetry":true,"critical":true,
                   "compensate":{"method":"POST","url":"http://localhost:8099/payments/refund",
                     "body":{"paymentId":"{{steps.payment.body.paymentId}}"}}},
                  {"id":"email","method":"POST","url":"http://localhost:8099/email/send"}]}""");
        Step payment = def.step(0);
        assertThat(payment.method()).isEqualTo("POST");
        assertThat(payment.compensate().timeoutMs()).isEqualTo(3000);
        assertThat(payment.compensate().retry().maxAttempts()).isEqualTo(4);
        Step email = def.step(1);
        assertThat(email.timeoutMs()).isEqualTo(5000);
        assertThat(email.retry().maxAttempts()).isEqualTo(3);
        assertThat(email.retry().backoff()).isEqualTo(Backoff.EXPONENTIAL);
        assertThat(email.retry().initialMs()).isEqualTo(1000L);
        assertThat(email.retry().maxMs()).isEqualTo(30000L);
        assertThat(email.retry().jitter()).isTrue();
        assertThat(email.safeToRetry()).isTrue();
        assertThat(email.stopsWorkflowOnFailure()).isTrue();
        assertThat(email.forwardCall().accepts(204)).isTrue();
        assertThat(email.forwardCall().accepts(302)).isFalse();
    }

    @Test
    void explicitFalseFlagsSurviveParsingAndStorage() throws Exception {
        WorkflowDefinition def = parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","critical":false,"safeToRetry":false}]}""");
        assertThat(def.step(0).critical()).isFalse();
        assertThat(def.step(0).safeToRetry()).isFalse();
        assertThat(def.step(0).stopsWorkflowOnFailure()).isFalse();
        WorkflowDefinition stored = mapper.treeToValue(mapper.valueToTree(def), WorkflowDefinition.class).withDefaults();
        assertThat(stored.step(0).critical()).isFalse();
        assertThat(stored.step(0).forwardCall().safeToRetry()).isFalse();
    }

    @Test
    void templatesMayOnlyReferenceEarlierSteps() {
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[
                  {"id":"a","method":"POST","url":"http://h/a","body":{"x":"{{steps.b.body.id}}"}},
                  {"id":"b","method":"POST","url":"http://h/b"}]}"""), "steps[0].body");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","body":{"x":"{{steps.a.status}}"}}]}"""),
                "steps[0].body");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/{{steps.zz.body.id}}"}]}"""),
                "steps[0].url");
    }

    @Test
    void compensationMayReferenceItsOwnStep() throws Exception {
        WorkflowDefinition def = parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a",
                  "compensate":{"method":"DELETE","url":"http://h/a/{{steps.a.body.id}}"}}]}""");
        assertThat(def.step(0).compensate().method()).isEqualTo("DELETE");
    }

    @Test
    void stepIdsAreCheckedAndUnique() {
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"Bad_Id","method":"POST","url":"http://h/a"}]}"""), "steps[0].id");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a"},{"id":"a","method":"POST","url":"http://h/b"}]}"""),
                "steps[1].id");
    }

    @Test
    void stepCountIsBounded() {
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[]}"), "steps");
        StringBuilder many = new StringBuilder("{\"name\":\"wf\",\"steps\":[");
        for (int i = 0; i < 21; i++) {
            many.append(i == 0 ? "" : ",").append("{\"id\":\"s").append(i).append("\",\"method\":\"GET\",\"url\":\"http://h/x\"}");
        }
        many.append("]}");
        assertInvalid(() -> parse(many.toString()), "steps");
    }

    @Test
    void urlsMustBeAbsoluteHttp() {
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"/relative\"}]}"),
                "steps[0].url");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"ftp://h/x\"}]}"),
                "steps[0].url");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://{{trigger.host}}/x\"}]}"),
                "steps[0].url");
    }

    @Test
    void retryBoundsAreEnforced() {
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","retry":{"maxAttempts":0}}]}"""),
                "steps[0].retry.maxAttempts");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","retry":{"maxAttempts":11}}]}"""),
                "steps[0].retry.maxAttempts");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","retry":{"initialMs":5000,"maxMs":1000}}]}"""),
                "steps[0].retry.maxMs");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","retry":{"backoff":"LINEAR"}}]}"""),
                "steps[0].retry.backoff");
        assertInvalid(() -> parse("""
                {"name":"wf","steps":[{"id":"a","method":"POST","url":"http://h/a","timeoutMs":60000}]}"""),
                "steps[0].timeoutMs");
    }

    @Test
    void otherFieldsAreChecked() {
        assertInvalid(() -> parse("{\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\"}]}"), "name");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"FETCH\",\"url\":\"http://h/a\"}]}"),
                "steps[0].method");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"trigger\":{\"type\":\"cron\"},\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\"}]}"),
                "trigger.type");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"trigger\":{\"idempotencyKey\":\"orderId\"},\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\"}]}"),
                "trigger.idempotencyKey");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\",\"body\":{\"k\":\"{{nope.x}}\"}}]}"),
                "steps[0].body");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\",\"expect\":[700]}]}"),
                "steps[0].expect");
        assertInvalid(() -> parse("{\"name\":\"wf\",\"steps\":[{\"id\":\"a\",\"method\":\"POST\",\"url\":\"http://h/a\",\"timeoutMs\":\"soon\"}]}"),
                "steps[0].timeoutMs");
    }
}
