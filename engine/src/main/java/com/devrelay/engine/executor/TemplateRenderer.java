package com.devrelay.engine.executor;

import com.devrelay.engine.domain.WorkflowDefinition.CallSpec;
import com.devrelay.engine.exception.TemplateException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.NullNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import com.jayway.jsonpath.Configuration;
import com.jayway.jsonpath.JsonPath;
import com.jayway.jsonpath.Option;
import com.jayway.jsonpath.spi.json.JacksonJsonNodeJsonProvider;
import com.jayway.jsonpath.spi.mapper.JacksonMappingProvider;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.springframework.stereotype.Component;

/**
 * Renders {@code {{...}}} templates inside URLs, headers and JSON bodies. A string that consists of exactly one
 * template is replaced by the referenced JSON value, keeping its type; templates embedded in longer strings are
 * interpolated as text.
 */
@Component
public class TemplateRenderer {

    public static final String MASK = "******";
    public static final Pattern TEMPLATE = Pattern.compile("\\{\\{\\s*([^{}]*?)\\s*}}");
    private static final Pattern SECRET_NAME = Pattern.compile("[A-Za-z0-9_]{1,64}");
    private static final int PATH_CACHE_LIMIT = 4096;

    public enum Kind {
        TRIGGER,
        STEP_BODY,
        STEP_STATUS,
        SECRET,
        EXECUTION_ID
    }

    /** A parsed template expression. {@code path} is a JSONPath for TRIGGER and STEP_BODY. */
    public record Ref(Kind kind, String stepId, String path, String name) {
    }

    /** Values available to templates while rendering one call. */
    public record Context(UUID executionId, JsonNode trigger, Map<String, JsonNode> steps, Map<String, String> secrets) {
    }

    /** A call with every template resolved. */
    public record RenderedCall(String method, String url, Map<String, String> headers, JsonNode body) {
    }

    private final ObjectMapper mapper;
    private final Configuration jsonPathConfig;
    private final Map<String, JsonPath> compiled = new ConcurrentHashMap<>();

    public TemplateRenderer(ObjectMapper mapper) {
        this.mapper = mapper;
        this.jsonPathConfig = Configuration.builder()
                .jsonProvider(new JacksonJsonNodeJsonProvider(mapper))
                .mappingProvider(new JacksonMappingProvider(mapper))
                .options(Option.SUPPRESS_EXCEPTIONS, Option.DEFAULT_PATH_LEAF_TO_NULL)
                .build();
    }

    // ---------------------------------------------------------------- parsing

    public static Ref parse(String expression) {
        String e = expression.trim();
        if (e.equals("execution.id")) {
            return new Ref(Kind.EXECUTION_ID, null, null, null);
        }
        if (e.equals("trigger")) {
            return new Ref(Kind.TRIGGER, null, "$", null);
        }
        if (e.startsWith("trigger.") || e.startsWith("trigger[")) {
            return new Ref(Kind.TRIGGER, null, "$" + e.substring("trigger".length()), null);
        }
        if (e.startsWith("secrets.")) {
            String name = e.substring("secrets.".length());
            if (!SECRET_NAME.matcher(name).matches()) {
                throw new IllegalArgumentException("secret names must match [A-Za-z0-9_]{1,64}");
            }
            return new Ref(Kind.SECRET, null, null, name);
        }
        if (e.startsWith("steps.")) {
            String rest = e.substring("steps.".length());
            int dot = rest.indexOf('.');
            if (dot <= 0) {
                throw new IllegalArgumentException("expected steps.<stepId>.body or steps.<stepId>.status");
            }
            String stepId = rest.substring(0, dot);
            String tail = rest.substring(dot + 1);
            if (tail.equals("status")) {
                return new Ref(Kind.STEP_STATUS, stepId, null, null);
            }
            if (tail.equals("body")) {
                return new Ref(Kind.STEP_BODY, stepId, "$", null);
            }
            if (tail.startsWith("body.") || tail.startsWith("body[")) {
                return new Ref(Kind.STEP_BODY, stepId, "$" + tail.substring("body".length()), null);
            }
            throw new IllegalArgumentException("expected steps.<stepId>.body or steps.<stepId>.status");
        }
        throw new IllegalArgumentException("must start with trigger, steps, secrets or execution.id");
    }

    /** All template expressions found in a string, in order. */
    public static List<String> expressions(String text) {
        List<String> out = new ArrayList<>();
        if (text == null) {
            return out;
        }
        Matcher m = TEMPLATE.matcher(text);
        while (m.find()) {
            out.add(m.group(1));
        }
        return out;
    }

    /** Every string in a JSON tree that may carry templates, in document order. */
    public static List<String> strings(JsonNode node) {
        List<String> out = new ArrayList<>();
        collectStrings(node, out);
        return out;
    }

    private static void collectStrings(JsonNode node, List<String> out) {
        if (node == null) {
            return;
        }
        if (node.isTextual()) {
            out.add(node.asText());
        } else if (node.isContainerNode()) {
            node.forEach(child -> collectStrings(child, out));
        }
    }

    /** Names of every secret a call refers to. */
    public static Set<String> secretNames(CallSpec call) {
        List<String> texts = new ArrayList<>();
        texts.add(call.url());
        if (call.headers() != null) {
            texts.addAll(call.headers().values());
        }
        texts.addAll(strings(call.body()));
        Set<String> names = new LinkedHashSet<>();
        for (String text : texts) {
            for (String expression : expressions(text)) {
                try {
                    Ref ref = parse(expression);
                    if (ref.kind() == Kind.SECRET) {
                        names.add(ref.name());
                    }
                } catch (IllegalArgumentException ignored) {
                    // rejected at validation time; rendering reports it
                }
            }
        }
        return names;
    }

    // ---------------------------------------------------------------- rendering

    public RenderedCall render(CallSpec call, Context ctx, boolean mask) {
        Map<String, String> headers = new LinkedHashMap<>();
        if (call.headers() != null) {
            call.headers().forEach((k, v) -> headers.put(k, renderText(v, ctx, mask)));
        }
        return new RenderedCall(call.method(), renderText(call.url(), ctx, mask), headers, renderJson(call.body(), ctx, mask));
    }

    public JsonNode renderJson(JsonNode node, Context ctx, boolean mask) {
        if (node == null) {
            return null;
        }
        if (node.isTextual()) {
            return renderValue(node.asText(), ctx, mask);
        }
        if (node.isObject()) {
            ObjectNode out = mapper.createObjectNode();
            Iterator<Map.Entry<String, JsonNode>> fields = node.fields();
            while (fields.hasNext()) {
                Map.Entry<String, JsonNode> field = fields.next();
                out.set(field.getKey(), renderJson(field.getValue(), ctx, mask));
            }
            return out;
        }
        if (node.isArray()) {
            ArrayNode out = mapper.createArrayNode();
            node.forEach(child -> out.add(renderJson(child, ctx, mask)));
            return out;
        }
        return node;
    }

    public String renderText(String text, Context ctx, boolean mask) {
        if (text == null || !text.contains("{{")) {
            return text;
        }
        Matcher m = TEMPLATE.matcher(text);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            JsonNode value = resolve(parseOrFail(m.group(1)), ctx, mask);
            m.appendReplacement(sb, Matcher.quoteReplacement(asText(value)));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private JsonNode renderValue(String text, Context ctx, boolean mask) {
        Matcher m = TEMPLATE.matcher(text);
        if (m.matches()) {
            return resolve(parseOrFail(m.group(1)), ctx, mask);
        }
        return TextNode.valueOf(renderText(text, ctx, mask));
    }

    private static Ref parseOrFail(String expression) {
        try {
            return parse(expression);
        } catch (IllegalArgumentException e) {
            throw new TemplateException("Invalid template {{" + expression + "}}: " + e.getMessage());
        }
    }

    private JsonNode resolve(Ref ref, Context ctx, boolean mask) {
        return switch (ref.kind()) {
            case EXECUTION_ID -> TextNode.valueOf(String.valueOf(ctx.executionId()));
            case TRIGGER -> read(ctx.trigger(), ref.path());
            case STEP_STATUS -> {
                JsonNode output = ctx.steps() == null ? null : ctx.steps().get(ref.stepId());
                yield output == null || output.get("status") == null ? NullNode.getInstance() : output.get("status");
            }
            case STEP_BODY -> {
                JsonNode output = ctx.steps() == null ? null : ctx.steps().get(ref.stepId());
                yield output == null ? NullNode.getInstance() : read(output.get("body"), ref.path());
            }
            case SECRET -> {
                if (mask) {
                    yield TextNode.valueOf(MASK);
                }
                String value = ctx.secrets() == null ? null : ctx.secrets().get(ref.name());
                if (value == null) {
                    throw new TemplateException("Secret '" + ref.name() + "' is not defined");
                }
                yield TextNode.valueOf(value);
            }
        };
    }

    /** Evaluates a JSONPath against a document; missing values become JSON null. */
    public JsonNode read(JsonNode document, String path) {
        if (document == null || document.isNull() || document.isMissingNode()) {
            return NullNode.getInstance();
        }
        if ("$".equals(path)) {
            return document;
        }
        Object result = JsonPath.using(jsonPathConfig).parse(document).read(compile(path));
        if (result == null) {
            return NullNode.getInstance();
        }
        return result instanceof JsonNode node ? node : mapper.valueToTree(result);
    }

    /** Compiles and caches a path. Our own cache keeps JSONPath's lock-based cache off event-loop threads. */
    public JsonPath compile(String path) {
        JsonPath cached = compiled.get(path);
        if (cached != null) {
            return cached;
        }
        JsonPath fresh = JsonPath.compile(path);
        if (compiled.size() < PATH_CACHE_LIMIT) {
            compiled.putIfAbsent(path, fresh);
        }
        return fresh;
    }

    public static String asText(JsonNode value) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return "";
        }
        return value.isTextual() ? value.asText() : value.toString();
    }
}
