package com.devrelay.mock.controller;

import com.devrelay.mock.domain.ServiceName;
import com.devrelay.mock.dto.ChargeRequest;
import com.devrelay.mock.dto.EmailRequest;
import com.devrelay.mock.dto.OrderRequest;
import com.devrelay.mock.dto.RefundRequest;
import com.devrelay.mock.dto.ReleaseRequest;
import com.devrelay.mock.dto.StoredResponse;
import com.devrelay.mock.service.BehaviourService;
import com.devrelay.mock.service.CallContext;
import com.devrelay.mock.service.IdempotencyService;
import com.devrelay.mock.service.LedgerService;
import java.util.function.Function;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** The simulated downstream APIs: payments, inventory, shipping and email. */
@RestController
public class ProviderController {

    static final String IDEMPOTENCY_KEY = "Idempotency-Key";
    static final String REPLAYED_HEADER = "Idempotent-Replayed";

    private final BehaviourService behaviour;
    private final IdempotencyService idempotency;
    private final LedgerService ledger;

    public ProviderController(BehaviourService behaviour, IdempotencyService idempotency, LedgerService ledger) {
        this.behaviour = behaviour;
        this.idempotency = idempotency;
        this.ledger = ledger;
    }

    @PostMapping("/payments/charge")
    public Mono<ResponseEntity<Object>> charge(@RequestBody ChargeRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.PAYMENTS, "payments.charge", key, call -> ledger.charge(request, call));
    }

    @PostMapping("/payments/refund")
    public Mono<ResponseEntity<Object>> refund(@RequestBody RefundRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.PAYMENTS, "payments.refund", key, call -> ledger.refund(request, call));
    }

    @PostMapping("/inventory/reserve")
    public Mono<ResponseEntity<Object>> reserve(@RequestBody OrderRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.INVENTORY, "inventory.reserve", key, call -> ledger.reserve(request, call));
    }

    @PostMapping("/inventory/release")
    public Mono<ResponseEntity<Object>> release(@RequestBody ReleaseRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.INVENTORY, "inventory.release", key, call -> ledger.release(request, call));
    }

    @PostMapping("/shipping/create")
    public Mono<ResponseEntity<Object>> ship(@RequestBody OrderRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.SHIPPING, "shipping.create", key, call -> ledger.ship(request, call));
    }

    @PostMapping("/email/send")
    public Mono<ResponseEntity<Object>> email(@RequestBody EmailRequest request,
            @RequestHeader(name = IDEMPOTENCY_KEY, required = false) String key) {
        return handle(ServiceName.EMAIL, "email.send", key, call -> ledger.sendEmail(request, call));
    }

    /**
     * Latency and failure modes first (a rejected call has no effect), then the effect at most once per
     * Idempotency-Key, then the TIMEOUT stall (the effect has happened but the caller never hears about it).
     */
    private Mono<ResponseEntity<Object>> handle(ServiceName service, String operation, String key,
            Function<CallContext, StoredResponse> effect) {
        CallContext call = new CallContext(operation, key);
        return behaviour.beforeEffect(service, call)
                .then(Mono.fromCallable(() -> idempotency.execute(call, () -> effect.apply(call))))
                .flatMap(outcome -> behaviour.afterEffect(service, call).thenReturn(outcome))
                .map(ProviderController::toEntity);
    }

    private static ResponseEntity<Object> toEntity(IdempotencyService.Outcome outcome) {
        StoredResponse stored = outcome.response();
        return ResponseEntity.status(stored.status())
                .header(REPLAYED_HEADER, String.valueOf(outcome.replayed()))
                .body(stored.body());
    }
}
