package com.devrelay.engine.service;

import com.devrelay.engine.dto.HookAccepted;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.executor.TemplateRenderer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** Verifies and accepts webhook deliveries. Steps never run here; the scheduler picks them up. */
@Service
public class WebhookService {

    private static final int MAX_KEY_LENGTH = 200;

    private final WorkflowService workflows;
    private final ExecutionStateService state;
    private final CryptoService crypto;
    private final TemplateRenderer renderer;
    private final ObjectMapper mapper;

    public WebhookService(WorkflowService workflows, ExecutionStateService state, CryptoService crypto,
                          TemplateRenderer renderer, ObjectMapper mapper) {
        this.workflows = workflows;
        this.state = state;
        this.crypto = crypto;
        this.renderer = renderer;
        this.mapper = mapper;
    }

    public Mono<HookAccepted> receive(UUID workflowId, String signature, String idempotencyKey, byte[] rawBody) {
        byte[] body = rawBody == null ? new byte[0] : rawBody;
        return workflows.hookTarget(workflowId)
                .switchIfEmpty(Mono.error(ApiException.notFound("Workflow " + workflowId + " not found")))
                .flatMap(target -> {
                    String secret = crypto.decrypt(target.workflow().webhookSecret());
                    if (!crypto.verifySignature(secret, body, signature)) {
                        return Mono.error(new ApiException(HttpStatus.UNAUTHORIZED, "BAD_SIGNATURE",
                                "X-DevRelay-Signature does not match the request body"));
                    }
                    JsonNode input = parse(body);
                    String key = triggerKey(idempotencyKey, target.definition().trigger().idempotencyKey(), input, body);
                    return state.createExecution(workflowId, target.workflow().currentVersion(), target.definition(),
                                    key, input)
                            .map(created -> new HookAccepted(created.execution().id(), created.duplicate()));
                });
    }

    private JsonNode parse(byte[] body) {
        if (body.length == 0) {
            return mapper.createObjectNode();
        }
        try {
            return mapper.readTree(body);
        } catch (IOException e) {
            throw ApiException.badRequest("INVALID_JSON", "Request body is not valid JSON");
        }
    }

    /** Idempotency-Key header, else the definition's JSONPath, else a hash of the raw body. */
    String triggerKey(String header, String keyPath, JsonNode input, byte[] body) {
        if (header != null && !header.isBlank()) {
            return bounded(header.trim());
        }
        if (keyPath != null) {
            String value = TemplateRenderer.asText(renderer.read(input, keyPath));
            if (!value.isEmpty()) {
                return bounded(value);
            }
        }
        return "sha256:" + crypto.sha256Hex(body);
    }

    private String bounded(String key) {
        return key.length() <= MAX_KEY_LENGTH ? key : "sha256:" + crypto.sha256Hex(key.getBytes(StandardCharsets.UTF_8));
    }
}
