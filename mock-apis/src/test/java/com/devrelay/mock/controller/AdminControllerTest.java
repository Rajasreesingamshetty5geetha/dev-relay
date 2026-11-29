package com.devrelay.mock.controller;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.mock.dto.Ledger;
import java.util.Map;
import org.junit.jupiter.api.Test;

class AdminControllerTest extends MockApiTestSupport {

    @Test
    void listsAllServicesAsNormalByDefault() {
        client.get().uri("/admin/behaviour").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.length()").isEqualTo(4)
                .jsonPath("$[0].service").isEqualTo("payments")
                .jsonPath("$[1].service").isEqualTo("inventory")
                .jsonPath("$[2].service").isEqualTo("shipping")
                .jsonPath("$[3].service").isEqualTo("email")
                .jsonPath("$[*].mode").value(modes -> assertThat(modes.toString()).doesNotContain("FAIL"));
    }

    @Test
    void updateIsReflectedInList() {
        client.post().uri("/admin/behaviour")
                .bodyValue(Map.of("service", "inventory", "mode", "FLAKY", "failureRate", 0.3))
                .exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.service").isEqualTo("inventory")
                .jsonPath("$.mode").isEqualTo("FLAKY")
                .jsonPath("$.failureRate").isEqualTo(0.3);

        client.get().uri("/admin/behaviour").exchange()
                .expectBody().jsonPath("$[1].mode").isEqualTo("FLAKY");
    }

    @Test
    void rejectsBadBehaviourRequests() {
        client.post().uri("/admin/behaviour").bodyValue(Map.of("service", "warehouse", "mode", "FAIL"))
                .exchange().expectStatus().isBadRequest().expectBody().jsonPath("$.code").isEqualTo("BAD_REQUEST");
        client.post().uri("/admin/behaviour").bodyValue(Map.of("service", "payments", "mode", "EXPLODE"))
                .exchange().expectStatus().isBadRequest();
        client.post().uri("/admin/behaviour").bodyValue(Map.of("service", "payments"))
                .exchange().expectStatus().isBadRequest();
        client.post().uri("/admin/behaviour")
                .bodyValue(Map.of("service", "payments", "mode", "FLAKY", "failureRate", 1.5))
                .exchange().expectStatus().isBadRequest();
    }

    @Test
    void resetClearsLedgerKeysAndBehaviour() {
        post("/payments/charge", charge("o-1"), "k-1").expectStatus().isCreated();
        post("/payments/charge", charge("o-1"), "k-1").expectStatus().isCreated();
        setBehaviour("payments", "FAIL", null);

        client.post().uri("/admin/reset").exchange().expectStatus().isNoContent();

        Ledger ledger = ledger();
        assertThat(ledger.charges()).isEmpty();
        assertThat(ledger.duplicatesPrevented()).isZero();
        post("/payments/charge", charge("o-1"), "k-1")
                .expectStatus().isCreated()
                .expectHeader().valueEquals("Idempotent-Replayed", "false");
    }

    @Test
    void ledgerHasEveryListAndCounter() {
        client.get().uri("/admin/ledger").exchange()
                .expectStatus().isOk()
                .expectBody()
                .jsonPath("$.charges").isArray()
                .jsonPath("$.refunds").isArray()
                .jsonPath("$.reservations").isArray()
                .jsonPath("$.releases").isArray()
                .jsonPath("$.shipments").isArray()
                .jsonPath("$.duplicatesPrevented").isEqualTo(0);
    }

    @Test
    void prometheusEndpointExposesDuplicateCounter() {
        client.get().uri("/actuator/prometheus").exchange()
                .expectStatus().isOk()
                .expectBody(String.class)
                .value(text -> assertThat(text).contains("mock_idempotency_duplicates_prevented"));
    }

    @Test
    void corsAllowsTheUiOrigin() {
        client.options().uri("/admin/ledger")
                .header("Origin", "http://localhost:5174")
                .header("Access-Control-Request-Method", "GET")
                .exchange()
                .expectStatus().isOk()
                .expectHeader().valueEquals("Access-Control-Allow-Origin", "http://localhost:5174");
    }
}
