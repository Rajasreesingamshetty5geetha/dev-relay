package com.devrelay.mock.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.mock.dto.Ledger;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;

class IdempotencyTest extends MockApiTestSupport {

    @Test
    void sameKeyReplaysFirstResponseAndDoesNotChargeTwice() {
        Map<String, Object> first = post("/payments/charge", charge("o-1"), "exec-1:payment:FORWARD")
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Idempotent-Replayed", "false")
                .expectBody(JSON_MAP).returnResult().getResponseBody();

        Map<String, Object> second = post("/payments/charge", charge("o-1"), "exec-1:payment:FORWARD")
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Idempotent-Replayed", "true")
                .expectBody(JSON_MAP).returnResult().getResponseBody();

        assertThat(first).containsEntry("status", "CAPTURED").containsKey("paymentId");
        assertThat(second).isEqualTo(first);

        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(1);
        assertThat(ledger.charges().get(0).paymentId()).isEqualTo(first.get("paymentId"));
        assertThat(ledger.duplicatesPrevented()).isEqualTo(1);
    }

    @Test
    void differentKeysProduceSeparateEffects() {
        post("/payments/charge", charge("o-1"), "exec-1:payment:FORWARD").expectStatus().isCreated();
        post("/payments/charge", charge("o-1"), "exec-2:payment:FORWARD").expectStatus().isCreated();

        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(2);
        assertThat(ledger.duplicatesPrevented()).isZero();
    }

    @Test
    void withoutKeyEveryCallHasAnEffect() {
        post("/inventory/reserve", Map.of("orderId", "o-1"), null).expectStatus().isCreated();
        post("/inventory/reserve", Map.of("orderId", "o-1"), null).expectStatus().isCreated();

        assertThat(ledger().reservations()).hasSize(2);
    }

    @Test
    void sameKeyOnDifferentEndpointsIsIndependent() {
        post("/inventory/reserve", Map.of("orderId", "o-1"), "k-1").expectStatus().isCreated();
        post("/shipping/create", Map.of("orderId", "o-1"), "k-1").expectStatus().isCreated();

        Ledger ledger = ledger();
        assertThat(ledger.reservations()).hasSize(1);
        assertThat(ledger.shipments()).hasSize(1);
        assertThat(ledger.duplicatesPrevented()).isZero();
    }

    @Test
    void concurrentDuplicatesApplyTheEffectOnce() {
        Set<Object> paymentIds = ConcurrentHashMap.newKeySet();
        Flux.fromStream(IntStream.range(0, 20).boxed())
                .parallel(8)
                .runOn(Schedulers.boundedElastic())
                .doOnNext(i -> paymentIds.add(post("/payments/charge", charge("o-9"), "exec-9:payment:FORWARD")
                        .expectStatus().isCreated()
                        .expectBody(JSON_MAP).returnResult().getResponseBody().get("paymentId")))
                .sequential()
                .blockLast();

        assertThat(paymentIds).hasSize(1);
        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(1);
        assertThat(ledger.duplicatesPrevented()).isEqualTo(19);
    }

    @Test
    void everyEndpointHonoursTheKey() {
        String paymentId = (String) post("/payments/charge", charge("o-1"), "e:payment:FORWARD")
                .expectBody(JSON_MAP).returnResult().getResponseBody().get("paymentId");
        String reservationId = (String) post("/inventory/reserve", Map.of("orderId", "o-1"), "e:inventory:FORWARD")
                .expectBody(JSON_MAP).returnResult().getResponseBody().get("reservationId");

        for (int i = 0; i < 2; i++) {
            post("/payments/refund", Map.of("paymentId", paymentId), "e:payment:COMPENSATE")
                    .expectStatus().isOk().expectBody().jsonPath("$.refundId").exists();
            post("/inventory/release", Map.of("reservationId", reservationId), "e:inventory:COMPENSATE")
                    .expectStatus().isOk();
            post("/shipping/create", Map.of("orderId", "o-1"), "e:shipping:FORWARD")
                    .expectStatus().isCreated().expectBody().jsonPath("$.shipmentId").exists();
            post("/email/send", Map.of("to", "a@example.com", "subject", "Hi"), "e:email:FORWARD")
                    .expectStatus().isAccepted();
        }

        Ledger ledger = ledger();
        assertThat(ledger.refunds()).hasSize(1);
        assertThat(ledger.releases()).hasSize(1);
        assertThat(ledger.shipments()).hasSize(1);
        assertThat(ledger.duplicatesPrevented()).isEqualTo(4);
    }

    @Test
    void failedCallIsNotStoredSoARetryWithTheSameKeySucceeds() {
        setBehaviour("payments", "FAIL", null);
        post("/payments/charge", charge("o-1"), "exec-1:payment:FORWARD").expectStatus().is5xxServerError();

        setBehaviour("payments", "NORMAL", null);
        post("/payments/charge", charge("o-1"), "exec-1:payment:FORWARD")
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Idempotent-Replayed", "false");

        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(1);
        assertThat(ledger.duplicatesPrevented()).isZero();
    }
}
