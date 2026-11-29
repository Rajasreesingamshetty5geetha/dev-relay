package com.devrelay.engine.service;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.domain.WorkflowDefinition;
import com.devrelay.engine.domain.WorkflowDefinition.Compensate;
import com.devrelay.engine.domain.WorkflowDefinition.Retry;
import com.devrelay.engine.domain.WorkflowDefinition.Step;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.executor.TemplateRenderer;
import com.devrelay.engine.executor.TemplateRenderer.Kind;
import com.devrelay.engine.executor.TemplateRenderer.Ref;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonMappingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.jayway.jsonpath.InvalidPathException;
import com.jayway.jsonpath.JsonPath;
import java.net.URI;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/** Parses a workflow definition, rejects anything outside the documented rules and fills in defaults. */
@Component
public class DefinitionValidator {

    private static final Pattern STEP_ID = Pattern.compile("[a-z0-9-]{1,40}");
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9 ._-]{0,99}");
    private static final Pattern HEADER_NAME = Pattern.compile("[!#$%&'*+.^_`|~0-9A-Za-z-]{1,100}");
    private static final Set<String> METHODS = Set.of("GET", "POST", "PUT", "PATCH", "DELETE");
    private static final long MIN_BACKOFF_MS = 10;
    private static final int MIN_TIMEOUT_MS = 100;

    private final ObjectMapper mapper;
    private final DevRelayProperties.Limits limits;

    public DefinitionValidator(ObjectMapper mapper, DevRelayProperties props) {
        this.mapper = mapper;
        this.limits = props.limits();
    }

    public WorkflowDefinition parse(JsonNode node) {
        if (node == null || !node.isObject()) {
            throw invalid("definition", "definition must be a JSON object");
        }
        WorkflowDefinition raw;
        try {
            raw = mapper.treeToValue(node, WorkflowDefinition.class);
        } catch (JsonMappingException e) {
            throw invalid(path(e), "invalid value: " + e.getOriginalMessage());
        } catch (JsonProcessingException e) {
            throw invalid("definition", "invalid definition: " + e.getOriginalMessage());
        }
        if (raw.steps() != null) {
            for (int i = 0; i < raw.steps().size(); i++) {
                if (raw.steps().get(i) == null) {
                    throw invalid("steps[" + i + "]", "step must be an object");
                }
            }
        }
        WorkflowDefinition def = raw.withDefaults();
        validate(def);
        return def;
    }

    private void validate(WorkflowDefinition def) {
        if (def.name() == null || !NAME.matcher(def.name()).matches()) {
            throw invalid("name", "name is required: 1-100 letters, digits, spaces, '.', '_' or '-'");
        }
        if (!"webhook".equals(def.trigger().type())) {
            throw invalid("trigger.type", "trigger.type must be \"webhook\"");
        }
        String keyPath = def.trigger().idempotencyKey();
        if (keyPath != null) {
            if (!keyPath.startsWith("$")) {
                throw invalid("trigger.idempotencyKey", "idempotencyKey must be a JSONPath starting with $");
            }
            checkPath("trigger.idempotencyKey", keyPath);
        }
        List<Step> steps = def.steps();
        if (steps.isEmpty() || steps.size() > limits.maxSteps()) {
            throw invalid("steps", "a workflow needs between 1 and " + limits.maxSteps() + " steps");
        }
        Set<String> earlier = new HashSet<>();
        for (int i = 0; i < steps.size(); i++) {
            Step step = steps.get(i);
            String f = "steps[" + i + "]";
            if (step.id() == null || !STEP_ID.matcher(step.id()).matches()) {
                throw invalid(f + ".id", "step id must match [a-z0-9-]{1,40}");
            }
            if (earlier.contains(step.id())) {
                throw invalid(f + ".id", "duplicate step id '" + step.id() + "'");
            }
            checkCall(f, step.method(), step.url(), step.headers(), step.body(), step.timeoutMs(), step.expect(),
                    step.retry(), earlier);
            Compensate c = step.compensate();
            if (c != null) {
                Set<String> visible = new HashSet<>(earlier);
                visible.add(step.id());
                checkCall(f + ".compensate", c.method(), c.url(), c.headers(), c.body(), c.timeoutMs(), c.expect(),
                        c.retry(), visible);
            }
            earlier.add(step.id());
        }
    }

    private void checkCall(String f, String method, String url, Map<String, String> headers, JsonNode body,
                           Integer timeoutMs, List<Integer> expect, Retry retry, Set<String> visibleSteps) {
        if (method == null || !METHODS.contains(method)) {
            throw invalid(f + ".method", "method must be one of " + METHODS);
        }
        checkUrl(f + ".url", url);
        checkTemplates(f + ".url", url, visibleSteps);
        for (Map.Entry<String, String> h : headers.entrySet()) {
            if (!HEADER_NAME.matcher(h.getKey()).matches()) {
                throw invalid(f + ".headers", "invalid header name '" + h.getKey() + "'");
            }
            if (h.getValue() == null) {
                throw invalid(f + ".headers." + h.getKey(), "header value must be a string");
            }
            checkTemplates(f + ".headers." + h.getKey(), h.getValue(), visibleSteps);
        }
        for (String text : TemplateRenderer.strings(body)) {
            checkTemplates(f + ".body", text, visibleSteps);
        }
        if (timeoutMs == null || timeoutMs < MIN_TIMEOUT_MS || timeoutMs > limits.maxTimeoutMs()) {
            throw invalid(f + ".timeoutMs", "timeoutMs must be between " + MIN_TIMEOUT_MS + " and " + limits.maxTimeoutMs());
        }
        if (expect != null) {
            if (expect.isEmpty()) {
                throw invalid(f + ".expect", "expect must list at least one status code");
            }
            for (Integer code : expect) {
                if (code == null || code < 100 || code > 599) {
                    throw invalid(f + ".expect", "expect entries must be HTTP status codes (100-599)");
                }
            }
        }
        checkRetry(f + ".retry", retry);
    }

    private void checkRetry(String f, Retry r) {
        if (r.maxAttempts() < 1 || r.maxAttempts() > limits.maxAttempts()) {
            throw invalid(f + ".maxAttempts", "maxAttempts must be between 1 and " + limits.maxAttempts());
        }
        if (r.initialMs() < MIN_BACKOFF_MS || r.initialMs() > limits.maxBackoffMs()) {
            throw invalid(f + ".initialMs", "initialMs must be between " + MIN_BACKOFF_MS + " and " + limits.maxBackoffMs());
        }
        if (r.maxMs() < r.initialMs() || r.maxMs() > limits.maxBackoffMs()) {
            throw invalid(f + ".maxMs", "maxMs must be at least initialMs and at most " + limits.maxBackoffMs());
        }
    }

    private void checkUrl(String f, String url) {
        if (url == null || url.isBlank()) {
            throw invalid(f, "url is required");
        }
        String probe = TemplateRenderer.TEMPLATE.matcher(url).replaceAll("x");
        URI uri;
        try {
            uri = URI.create(probe);
        } catch (IllegalArgumentException e) {
            throw invalid(f, "url is not a valid URI");
        }
        String scheme = uri.getScheme();
        if (scheme == null || !(scheme.equalsIgnoreCase("http") || scheme.equalsIgnoreCase("https"))) {
            throw invalid(f, "url must be an absolute http or https URL");
        }
        if (uri.getHost() == null) {
            throw invalid(f, "url must contain a host");
        }
        int schemeEnd = url.indexOf("://");
        int hostEnd = url.indexOf('/', schemeEnd + 3);
        String authority = hostEnd < 0 ? url.substring(schemeEnd + 3) : url.substring(schemeEnd + 3, hostEnd);
        if (authority.contains("{{")) {
            throw invalid(f, "templates are not allowed in the URL host");
        }
    }

    private void checkTemplates(String f, String text, Set<String> visibleSteps) {
        if (text == null) {
            return;
        }
        int open = text.indexOf("{{");
        if (open >= 0 && TemplateRenderer.expressions(text).isEmpty()) {
            throw invalid(f, "unterminated template");
        }
        for (String expression : TemplateRenderer.expressions(text)) {
            Ref ref;
            try {
                ref = TemplateRenderer.parse(expression);
            } catch (IllegalArgumentException e) {
                throw invalid(f, "invalid template {{" + expression + "}}: " + e.getMessage());
            }
            if ((ref.kind() == Kind.STEP_BODY || ref.kind() == Kind.STEP_STATUS) && !visibleSteps.contains(ref.stepId())) {
                throw invalid(f, "template {{" + expression + "}} refers to step '" + ref.stepId()
                        + "', which does not run before this point");
            }
            if (ref.path() != null) {
                checkPath(f, ref.path());
            }
        }
    }

    private static void checkPath(String f, String path) {
        try {
            JsonPath.compile(path);
        } catch (InvalidPathException | IllegalArgumentException e) {
            throw invalid(f, "invalid JSONPath " + path + ": " + e.getMessage());
        }
    }

    private static String path(JsonMappingException e) {
        StringBuilder sb = new StringBuilder();
        for (JsonMappingException.Reference ref : e.getPath()) {
            if (ref.getFieldName() != null) {
                if (!sb.isEmpty()) {
                    sb.append('.');
                }
                sb.append(ref.getFieldName());
            } else if (ref.getIndex() >= 0) {
                sb.append('[').append(ref.getIndex()).append(']');
            }
        }
        return sb.isEmpty() ? "definition" : sb.toString();
    }

    private static ApiException invalid(String field, String message) {
        return ApiException.invalidDefinition(field, message);
    }
}
