package com.devrelay.mock.controller;

import com.devrelay.mock.dto.Ledger;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.test.web.reactive.server.WebTestClient;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "devrelay.mock.latency.min-ms=0",
        "devrelay.mock.latency.max-ms=0",
        "devrelay.mock.hang-ms=3000"
})
@AutoConfigureObservability
abstract class MockApiTestSupport {

    protected static final ParameterizedTypeReference<Map<String, Object>> JSON_MAP =
            new ParameterizedTypeReference<>() {
            };

    @Autowired
    protected WebTestClient client;

    @BeforeEach
    void resetState() {
        client.post().uri("/admin/reset").exchange().expectStatus().isNoContent();
    }

    protected WebTestClient.ResponseSpec post(String uri, Object body, String idempotencyKey) {
        WebTestClient.RequestBodySpec spec = client.post().uri(uri).contentType(MediaType.APPLICATION_JSON);
        if (idempotencyKey != null) {
            spec.header("Idempotency-Key", idempotencyKey);
        }
        return spec.bodyValue(body).exchange();
    }

    protected void setBehaviour(String service, String mode, Double failureRate) {
        Map<String, Object> body = failureRate == null
                ? Map.of("service", service, "mode", mode)
                : Map.of("service", service, "mode", mode, "failureRate", failureRate);
        client.post().uri("/admin/behaviour").bodyValue(body).exchange().expectStatus().isOk();
    }

    protected Ledger ledger() {
        return client.get().uri("/admin/ledger").exchange()
                .expectStatus().isOk()
                .expectBody(Ledger.class).returnResult().getResponseBody();
    }

    protected static Map<String, Object> charge(String orderId) {
        return Map.of("orderId", orderId, "amount", 49.99);
    }
}
