package com.devrelay.mock.controller;

import com.devrelay.mock.dto.BehaviourRequest;
import com.devrelay.mock.dto.BehaviourSetting;
import com.devrelay.mock.dto.Ledger;
import com.devrelay.mock.service.BehaviourService;
import com.devrelay.mock.service.IdempotencyService;
import com.devrelay.mock.service.LedgerService;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import reactor.core.publisher.Mono;

/** Controls for demos and tests: switch failure modes, inspect the ledger, wipe state. */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private static final Logger log = LoggerFactory.getLogger(AdminController.class);

    private final BehaviourService behaviour;
    private final IdempotencyService idempotency;
    private final LedgerService ledger;

    public AdminController(BehaviourService behaviour, IdempotencyService idempotency, LedgerService ledger) {
        this.behaviour = behaviour;
        this.idempotency = idempotency;
        this.ledger = ledger;
    }

    @PostMapping("/behaviour")
    public Mono<BehaviourSetting> setBehaviour(@RequestBody BehaviourRequest request) {
        return Mono.fromCallable(() -> behaviour.update(request));
    }

    @GetMapping("/behaviour")
    public Mono<List<BehaviourSetting>> behaviours() {
        return Mono.fromCallable(behaviour::all);
    }

    @GetMapping("/ledger")
    public Mono<Ledger> ledger() {
        return Mono.fromCallable(() -> ledger.snapshot(idempotency.duplicatesPrevented()));
    }

    @PostMapping("/reset")
    public Mono<ResponseEntity<Void>> reset() {
        return Mono.fromRunnable(() -> {
            ledger.reset();
            idempotency.reset();
            behaviour.reset();
            log.info("Mock state reset");
        }).thenReturn(ResponseEntity.noContent().build());
    }
}
