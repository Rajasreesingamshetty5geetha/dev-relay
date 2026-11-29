package com.devrelay.mock.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.devrelay.mock.dto.Ledger;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

class BehaviourModeTest extends MockApiTestSupport {

    @Test
    void normalModeAnswersEveryEndpoint() {
        String paymentId = (String) post("/payments/charge", charge("o-1"), null)
                .expectStatus().isCreated()
                .expectBody(JSON_MAP).returnResult().getResponseBody().get("paymentId");
        post("/payments/refund", Map.of("paymentId", paymentId), null)
                .expectStatus().isOk().expectBody().jsonPath("$.refundId").exists();
        String reservationId = (String) post("/inventory/reserve", Map.of("orderId", "o-1"), null)
                .expectStatus().isCreated()
                .expectBody(JSON_MAP).returnResult().getResponseBody().get("reservationId");
        post("/inventory/release", Map.of("reservationId", reservationId), null).expectStatus().isOk();
        post("/shipping/create", Map.of("orderId", "o-1"), null)
                .expectStatus().isCreated().expectBody().jsonPath("$.shipmentId").exists();
        post("/email/send", Map.of("to", "a@example.com", "subject", "Order shipped"), null)
                .expectStatus().isAccepted();

        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(1);
        assertThat(ledger.refunds()).hasSize(1);
        assertThat(ledger.reservations()).hasSize(1);
        assertThat(ledger.releases()).hasSize(1);
        assertThat(ledger.shipments()).hasSize(1);
    }

    @Test
    void failModeAlwaysAnswers500WithoutEffect() {
        setBehaviour("inventory", "FAIL", null);

        for (int i = 0; i < 3; i++) {
            post("/inventory/reserve", Map.of("orderId", "o-1"), "k-" + i)
                    .expectStatus().isEqualTo(500)
                    .expectBody().jsonPath("$.code").isEqualTo("SIMULATED_FAILURE")
                    .jsonPath("$.message").exists();
        }
        assertThat(ledger().reservations()).isEmpty();
    }

    @Test
    void behaviourIsPerService() {
        setBehaviour("inventory", "FAIL", null);

        post("/payments/charge", charge("o-1"), null).expectStatus().isCreated();
        post("/shipping/create", Map.of("orderId", "o-1"), null).expectStatus().isCreated();
        post("/inventory/reserve", Map.of("orderId", "o-1"), null).expectStatus().isEqualTo(500);
    }

    @Test
    void flakyWithRateOneAlwaysFails() {
        setBehaviour("shipping", "FLAKY", 1.0);

        for (int i = 0; i < 5; i++) {
            post("/shipping/create", Map.of("orderId", "o-1"), null)
                    .expectStatus().isEqualTo(500)
                    .expectBody().jsonPath("$.code").isEqualTo("SIMULATED_FAILURE");
        }
        assertThat(ledger().shipments()).isEmpty();
    }

    @Test
    void flakyWithRateZeroNeverFails() {
        setBehaviour("shipping", "FLAKY", 0.0);

        for (int i = 0; i < 5; i++) {
            post("/shipping/create", Map.of("orderId", "o-1"), null).expectStatus().isCreated();
        }
        assertThat(ledger().shipments()).hasSize(5);
    }

    @Test
    void flakyWithoutRateUsesDefault() {
        client.post().uri("/admin/behaviour").bodyValue(Map.of("service", "email", "mode", "FLAKY"))
                .exchange()
                .expectStatus().isOk()
                .expectBody().jsonPath("$.failureRate").isEqualTo(0.5);
    }

    @Test
    void rateLimitAnswers429WithRetryAfter() {
        setBehaviour("email", "RATE_LIMIT", null);

        post("/email/send", Map.of("to", "a@example.com", "subject", "Hi"), null)
                .expectStatus().isEqualTo(429)
                .expectHeader().valueEquals("Retry-After", "2")
                .expectBody().jsonPath("$.code").isEqualTo("RATE_LIMITED");
    }

    @Test
    void timeoutModeAppliesEffectButNeverAnswersInTime() {
        setBehaviour("payments", "TIMEOUT", null);

        WebTestClient impatient = client.mutate().responseTimeout(Duration.ofMillis(700)).build();
        assertThatThrownBy(() -> impatient.post().uri("/payments/charge")
                .contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", "exec-7:payment:FORWARD")
                .bodyValue(charge("o-7"))
                .exchange())
                .hasMessageContaining("Timeout");

        Ledger afterTimeout = ledger();
        assertThat(afterTimeout.charges()).hasSize(1);

        setBehaviour("payments", "NORMAL", null);
        Map<String, Object> retried = post("/payments/charge", charge("o-7"), "exec-7:payment:FORWARD")
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Idempotent-Replayed", "true")
                .expectBody(JSON_MAP).returnResult().getResponseBody();

        assertThat(retried.get("paymentId")).isEqualTo(afterTimeout.charges().get(0).paymentId());
        Ledger ledger = ledger();
        assertThat(ledger.charges()).hasSize(1);
        assertThat(ledger.duplicatesPrevented()).isEqualTo(1);
    }

    @Test
    void timeoutModeEventuallyAnswersAfterTheHang() {
        setBehaviour("shipping", "TIMEOUT", null);

        long started = System.nanoTime();
        client.mutate().responseTimeout(Duration.ofSeconds(10)).build()
                .post().uri("/shipping/create")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("orderId", "o-1"))
                .exchange()
                .expectStatus().isCreated();
        assertThat(Duration.ofNanos(System.nanoTime() - started)).isGreaterThanOrEqualTo(Duration.ofMillis(2900));
    }

    @Test
    void refundOfUnknownPaymentIs404() {
        post("/payments/refund", Map.of("paymentId", "pay_missing"), null)
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("PAYMENT_NOT_FOUND");
    }

    @Test
    void releaseOfUnknownReservationIs404() {
        post("/inventory/release", Map.of("reservationId", "res_missing"), null)
                .expectStatus().isNotFound()
                .expectBody().jsonPath("$.code").isEqualTo("RESERVATION_NOT_FOUND");
    }

    @Test
    void missingFieldsAre400() {
        post("/payments/charge", Map.of("orderId", "o-1"), null)
                .expectStatus().isBadRequest()
                .expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST");
        post("/email/send", Map.of("to", "a@example.com"), null)
                .expectStatus().isBadRequest();
    }
}
