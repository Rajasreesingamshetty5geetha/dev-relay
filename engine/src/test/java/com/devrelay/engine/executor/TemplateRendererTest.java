package com.devrelay.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.devrelay.engine.domain.WorkflowDefinition.CallSpec;
import com.devrelay.engine.domain.WorkflowDefinition.Retry;
import com.devrelay.engine.exception.TemplateException;
import com.devrelay.engine.executor.TemplateRenderer.Context;
import com.devrelay.engine.executor.TemplateRenderer.Kind;
import com.devrelay.engine.executor.TemplateRenderer.RenderedCall;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class TemplateRendererTest {

    private final ObjectMapper mapper = new ObjectMapper();
    private final TemplateRenderer renderer = new TemplateRenderer(mapper);
    private final UUID executionId = UUID.fromString("00000000-0000-0000-0000-000000000042");

    private Context context() throws Exception {
        JsonNode trigger = mapper.readTree("""
                {"orderId":"o-1","amount":42.5,"vip":true,"items":[{"sku":"A"},{"sku":"B"}],"customer":{"name":"Ada"}}""");
        JsonNode payment = mapper.readTree("""
                {"status":201,"body":{"paymentId":"p-9","fees":[1,2]}}""");
        return new Context(executionId, trigger, Map.of("payment", payment), Map.of("API_KEY", "s3cr3t"));
    }

    private JsonNode render(String json) throws Exception {
        return renderer.renderJson(mapper.readTree(json), context(), false);
    }

    @Test
    void wholeValueTemplateKeepsTheSourceType() throws Exception {
        JsonNode out = render("""
                {"amount":"{{trigger.amount}}","vip":"{{ trigger.vip }}","items":"{{trigger.items}}",
                 "status":"{{steps.payment.status}}","customer":"{{trigger.customer}}"}""");
        assertThat(out.get("amount").isNumber()).isTrue();
        assertThat(out.get("amount").asDouble()).isEqualTo(42.5);
        assertThat(out.get("vip").isBoolean()).isTrue();
        assertThat(out.get("items").isArray()).isTrue();
        assertThat(out.get("items")).hasSize(2);
        assertThat(out.get("status").asInt()).isEqualTo(201);
        assertThat(out.get("customer").get("name").asText()).isEqualTo("Ada");
    }

    @Test
    void embeddedTemplatesAreInterpolatedAsText() throws Exception {
        JsonNode out = render("""
                {"note":"order {{trigger.orderId}} paid with {{steps.payment.body.paymentId}} ({{trigger.amount}})",
                 "exec":"run-{{execution.id}}","first":"{{trigger.items[0].sku}}"}""");
        assertThat(out.get("note").asText()).isEqualTo("order o-1 paid with p-9 (42.5)");
        assertThat(out.get("exec").asText()).isEqualTo("run-" + executionId);
        assertThat(out.get("first").asText()).isEqualTo("A");
    }

    @Test
    void nestedStructuresAndArraysAreRendered() throws Exception {
        JsonNode out = render("""
                {"outer":{"list":["{{trigger.orderId}}",7,{"fee":"{{steps.payment.body.fees[1]}}"}]}}""");
        assertThat(out.at("/outer/list/0").asText()).isEqualTo("o-1");
        assertThat(out.at("/outer/list/1").asInt()).isEqualTo(7);
        assertThat(out.at("/outer/list/2/fee").asInt()).isEqualTo(2);
    }

    @Test
    void missingValuesBecomeNullOrEmpty() throws Exception {
        JsonNode out = render("""
                {"whole":"{{trigger.nope}}","text":"x{{trigger.nope}}y","step":"{{steps.other.body.id}}"}""");
        assertThat(out.get("whole").isNull()).isTrue();
        assertThat(out.get("text").asText()).isEqualTo("xy");
        assertThat(out.get("step").isNull()).isTrue();
    }

    @Test
    void secretsAreResolvedOrMasked() throws Exception {
        CallSpec call = new CallSpec("POST", "http://host/pay?k={{secrets.API_KEY}}",
                Map.of("Authorization", "Bearer {{secrets.API_KEY}}"),
                mapper.readTree("{\"key\":\"{{secrets.API_KEY}}\"}"), 1000, null, Retry.DEFAULT, true);
        RenderedCall real = renderer.render(call, context(), false);
        RenderedCall masked = renderer.render(call, context(), true);
        assertThat(real.headers().get("Authorization")).isEqualTo("Bearer s3cr3t");
        assertThat(real.url()).isEqualTo("http://host/pay?k=s3cr3t");
        assertThat(real.body().get("key").asText()).isEqualTo("s3cr3t");
        assertThat(masked.headers().get("Authorization")).isEqualTo("Bearer " + TemplateRenderer.MASK);
        assertThat(masked.url()).doesNotContain("s3cr3t");
        assertThat(masked.body().toString()).doesNotContain("s3cr3t");
        assertThat(TemplateRenderer.secretNames(call)).containsExactly("API_KEY");
    }

    @Test
    void undefinedSecretFailsRendering() {
        assertThatThrownBy(() -> renderer.renderText("{{secrets.MISSING}}", context(), false))
                .isInstanceOf(TemplateException.class)
                .hasMessageContaining("MISSING");
    }

    @Test
    void expressionsAreParsed() {
        assertThat(TemplateRenderer.parse("trigger.orderId").path()).isEqualTo("$.orderId");
        assertThat(TemplateRenderer.parse("trigger").path()).isEqualTo("$");
        assertThat(TemplateRenderer.parse("steps.pay.body.items[0].id").path()).isEqualTo("$.items[0].id");
        assertThat(TemplateRenderer.parse("steps.pay.body").path()).isEqualTo("$");
        assertThat(TemplateRenderer.parse("steps.pay.status").kind()).isEqualTo(Kind.STEP_STATUS);
        assertThat(TemplateRenderer.parse("secrets.X_1").name()).isEqualTo("X_1");
        assertThat(TemplateRenderer.parse("execution.id").kind()).isEqualTo(Kind.EXECUTION_ID);
        assertThatThrownBy(() -> TemplateRenderer.parse("env.HOME")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TemplateRenderer.parse("steps.pay.headers")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> TemplateRenderer.parse("secrets.bad-name")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void textWithoutTemplatesIsUntouched() throws Exception {
        assertThat(renderer.renderText("plain {text}", context(), false)).isEqualTo("plain {text}");
        assertThat(render("{\"n\":5,\"s\":\"x\"}").toString()).isEqualTo("{\"n\":5,\"s\":\"x\"}");
    }
}
