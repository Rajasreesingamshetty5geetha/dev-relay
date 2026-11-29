package com.devrelay.engine;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.dto.ExecutionDetail;
import com.devrelay.engine.dto.HookAccepted;
import com.devrelay.engine.dto.WorkflowCreated;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import com.github.tomakehurst.wiremock.stubbing.ServeEvent;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Predicate;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.reactive.server.EntityExchangeResult;
import org.springframework.test.web.reactive.server.WebTestClient;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;

/**
 * Shared infrastructure: one PostgreSQL, one Redis and one WireMock server for the whole run. Each test uses its
 * own workflow name and WireMock path prefix, so tests do not see each other's traffic.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
@AutoConfigureObservability(tracing = false)
abstract class IntegrationTestSupport {

    static final String API_KEY = "test-api-key";

    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("devrelay")
            .withUsername("devrelay")
            .withPassword("devrelay");
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    static final WireMockServer WIREMOCK = new WireMockServer(WireMockConfiguration.options().dynamicPort());

    static {
        POSTGRES.start();
        REDIS.start();
        WIREMOCK.start();
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("spring.r2dbc.url", () -> "r2dbc:postgresql://" + POSTGRES.getHost() + ":"
                + POSTGRES.getMappedPort(5432) + "/devrelay");
        registry.add("spring.r2dbc.username", POSTGRES::getUsername);
        registry.add("spring.r2dbc.password", POSTGRES::getPassword);
        registry.add("spring.flyway.url", POSTGRES::getJdbcUrl);
        registry.add("spring.flyway.user", POSTGRES::getUsername);
        registry.add("spring.flyway.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("devrelay.api-key", () -> API_KEY);
        registry.add("devrelay.scheduler.poll-ms", () -> "50");
        registry.add("devrelay.scheduler.reaper-ms", () -> "250");
        registry.add("devrelay.scheduler.drain-timeout", () -> "10s");
        // All test traffic goes to one WireMock host; keep its breaker out of the way of failure scenarios.
        registry.add("devrelay.resilience.minimum-number-of-calls", () -> "1000");
        registry.add("devrelay.resilience.sliding-window-size", () -> "1000");
    }

    @Autowired
    WebTestClient rawClient;

    @Autowired
    ObjectMapper mapper;

    @LocalServerPort
    int port;

    WebTestClient client;
    String prefix;

    @BeforeEach
    void setUpClient() {
        client = rawClient.mutate()
                .responseTimeout(Duration.ofSeconds(30))
                .defaultHeader("X-Api-Key", API_KEY)
                .build();
        prefix = "/t-" + UUID.randomUUID().toString().substring(0, 8);
    }

    String target() {
        return "http://localhost:" + WIREMOCK.port() + prefix;
    }

    static String uniqueName(String base) {
        return base + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    WorkflowCreated createWorkflow(String definitionJson) throws Exception {
        JsonNode definition = mapper.readTree(definitionJson);
        WorkflowCreated created = client.post().uri("/api/workflows")
                .contentType(MediaType.APPLICATION_JSON)
                .bodyValue(Map.of("definition", definition))
                .exchange()
                .expectStatus().isCreated()
                .expectBody(WorkflowCreated.class)
                .returnResult()
                .getResponseBody();
        assertThat(created).isNotNull();
        assertThat(created.webhookSecret()).isNotBlank();
        return created;
    }

    static String sign(String secret, byte[] body) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return "sha256=" + HexFormat.of().formatHex(mac.doFinal(body));
    }

    EntityExchangeResult<HookAccepted> sendHook(WorkflowCreated wf, String body) throws Exception {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return rawClient.post().uri("/hooks/" + wf.id())
                .contentType(MediaType.APPLICATION_JSON)
                .header("X-DevRelay-Signature", sign(wf.webhookSecret(), bytes))
                .bodyValue(bytes)
                .exchange()
                .expectBody(HookAccepted.class)
                .returnResult();
    }

    UUID trigger(WorkflowCreated wf, String body) throws Exception {
        EntityExchangeResult<HookAccepted> result = sendHook(wf, body);
        assertThat(result.getStatus().value()).isEqualTo(202);
        assertThat(result.getResponseBody()).isNotNull();
        assertThat(result.getResponseBody().duplicate()).isFalse();
        return result.getResponseBody().executionId();
    }

    ExecutionDetail detail(UUID executionId) {
        return client.get().uri("/api/executions/" + executionId)
                .exchange()
                .expectStatus().isOk()
                .expectBody(ExecutionDetail.class)
                .returnResult()
                .getResponseBody();
    }

    ExecutionDetail awaitStatus(UUID executionId, ExecutionStatus status) throws InterruptedException {
        return await(executionId, d -> d.execution().status() == status, "status " + status);
    }

    ExecutionDetail await(UUID executionId, Predicate<ExecutionDetail> condition, String what)
            throws InterruptedException {
        Instant deadline = Instant.now().plusSeconds(30);
        ExecutionDetail last = null;
        while (Instant.now().isBefore(deadline)) {
            last = detail(executionId);
            if (condition.test(last)) {
                return last;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("Execution " + executionId + " did not reach " + what + "; last state: "
                + (last == null ? "none" : last.execution() + " steps " + last.steps()));
    }

    /** URLs (without the test prefix) WireMock received for this test, oldest first. */
    List<String> receivedPaths() {
        List<ServeEvent> events = new ArrayList<>(WIREMOCK.getAllServeEvents());
        List<String> out = new ArrayList<>();
        for (int i = events.size() - 1; i >= 0; i--) {
            String url = events.get(i).getRequest().getUrl();
            if (url.startsWith(prefix + "/")) {
                out.add(url.substring(prefix.length()));
            }
        }
        return out;
    }

    List<ServeEvent> received(String path) {
        List<ServeEvent> events = new ArrayList<>(WIREMOCK.getAllServeEvents());
        List<ServeEvent> out = new ArrayList<>();
        for (int i = events.size() - 1; i >= 0; i--) {
            if (events.get(i).getRequest().getUrl().equals(prefix + path)) {
                out.add(events.get(i));
            }
        }
        return out;
    }
}
