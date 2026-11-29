package com.devrelay.engine.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Workflow definition as stored in {@code workflow_versions.definition}. Parsed values may contain nulls;
 * {@link #withDefaults()} fills in every documented default.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public record WorkflowDefinition(String name, Trigger trigger, List<Step> steps) {

    public static final int DEFAULT_TIMEOUT_MS = 5000;

    public WorkflowDefinition withDefaults() {
        Trigger t = trigger == null ? new Trigger("webhook", null) : trigger.withDefaults();
        List<Step> s = steps == null ? List.of() : steps.stream().map(st -> st == null ? null : st.withDefaults()).toList();
        return new WorkflowDefinition(name, t, s);
    }

    public Step step(int index) {
        return steps.get(index);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Trigger(String type, String idempotencyKey) {
        Trigger withDefaults() {
            return new Trigger(type == null ? "webhook" : type, blankToNull(idempotencyKey));
        }
    }

    public enum Backoff {
        FIXED,
        EXPONENTIAL
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Retry(Integer maxAttempts, Backoff backoff, Long initialMs, Long maxMs, Boolean jitter) {

        public static final Retry DEFAULT = new Retry(3, Backoff.EXPONENTIAL, 1000L, 30000L, true);

        public Retry withDefaults() {
            return new Retry(
                    maxAttempts == null ? DEFAULT.maxAttempts : maxAttempts,
                    backoff == null ? DEFAULT.backoff : backoff,
                    initialMs == null ? DEFAULT.initialMs : initialMs,
                    maxMs == null ? DEFAULT.maxMs : maxMs,
                    jitter == null ? DEFAULT.jitter : jitter);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Compensate(
            String method,
            String url,
            Map<String, String> headers,
            JsonNode body,
            Integer timeoutMs,
            List<Integer> expect,
            Retry retry) {

        Compensate withDefaults(int stepTimeoutMs, Retry stepRetry) {
            return new Compensate(
                    upper(method),
                    url,
                    headers == null ? new LinkedHashMap<>() : headers,
                    absentToNull(body),
                    timeoutMs == null ? stepTimeoutMs : timeoutMs,
                    expect,
                    retry == null ? stepRetry : retry.withDefaults());
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record Step(
            String id,
            String method,
            String url,
            Map<String, String> headers,
            JsonNode body,
            Integer timeoutMs,
            List<Integer> expect,
            Retry retry,
            Boolean safeToRetry,
            Boolean critical,
            Compensate compensate) {

        Step withDefaults() {
            Retry r = retry == null ? Retry.DEFAULT : retry.withDefaults();
            int timeout = timeoutMs == null ? DEFAULT_TIMEOUT_MS : timeoutMs;
            return new Step(
                    id,
                    upper(method),
                    url,
                    headers == null ? new LinkedHashMap<>() : headers,
                    absentToNull(body),
                    timeout,
                    expect,
                    r,
                    safeToRetry == null || safeToRetry,
                    critical == null || critical,
                    compensate == null ? null : compensate.withDefaults(timeout, r));
        }

        @JsonIgnore
        public boolean stopsWorkflowOnFailure() {
            return critical == null || critical;
        }

        @JsonIgnore
        public CallSpec forwardCall() {
            return new CallSpec(method, url, headers, body, timeoutMs, expect, retry, safeToRetry == null || safeToRetry);
        }

        @JsonIgnore
        public CallSpec compensationCall() {
            Compensate c = compensate;
            return new CallSpec(c.method(), c.url(), c.headers(), c.body(), c.timeoutMs(), c.expect(), c.retry(),
                    safeToRetry == null || safeToRetry);
        }
    }

    /** Everything needed to make one outbound call, for either a forward step or its compensation. */
    public record CallSpec(
            String method,
            String url,
            Map<String, String> headers,
            JsonNode body,
            int timeoutMs,
            List<Integer> expect,
            Retry retry,
            boolean safeToRetry) {

        public boolean accepts(int status) {
            if (expect == null || expect.isEmpty()) {
                return status >= 200 && status <= 299;
            }
            return expect.contains(status);
        }
    }

    private static String upper(String value) {
        return value == null ? null : value.trim().toUpperCase(Locale.ROOT);
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static JsonNode absentToNull(JsonNode node) {
        return node == null || node.isNull() || node.isMissingNode() ? null : node;
    }
}
