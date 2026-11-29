package com.devrelay.engine.controller;

import com.devrelay.engine.dto.HookAccepted;
import com.devrelay.engine.service.WebhookService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

@RestController
public class HookController {

    public static final String SIGNATURE_HEADER = "X-DevRelay-Signature";

    private final WebhookService webhooks;
    private final MeterRegistry meters;
    private final Timer latency;

    public HookController(WebhookService webhooks, MeterRegistry meters) {
        this.webhooks = webhooks;
        this.meters = meters;
        this.latency = Timer.builder("devrelay.webhook.latency")
                .description("Time to verify and accept a webhook delivery")
                .register(meters);
    }

    @PostMapping("/hooks/{workflowId}")
    public Mono<ResponseEntity<HookAccepted>> receive(
            @PathVariable UUID workflowId,
            @RequestHeader(value = SIGNATURE_HEADER, required = false) String signature,
            @RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
            @RequestBody(required = false) byte[] body) {
        return Mono.defer(() -> {
            Timer.Sample sample = Timer.start(meters);
            return webhooks.receive(workflowId, signature, idempotencyKey, body)
                    .map(accepted -> ResponseEntity
                            .status(accepted.duplicate() ? HttpStatus.OK : HttpStatus.ACCEPTED)
                            .body(accepted))
                    .doFinally(s -> sample.stop(latency));
        });
    }
}
