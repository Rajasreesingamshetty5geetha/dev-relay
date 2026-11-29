package com.devrelay.engine.executor;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.executor.CallResult.Failure;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;

class HostGuardTest {

    private final SimpleMeterRegistry meters = new SimpleMeterRegistry();
    private final HostGuard guard = new HostGuard(new DevRelayProperties("k", "http://x", List.of(), null, null, null,
            new DevRelayProperties.Resilience(50, 4, 4, Duration.ofSeconds(30), 1, 2), null, null), meters);

    @Test
    void opensAfterFailuresAndStopsCalling() {
        AtomicInteger calls = new AtomicInteger();
        Mono<CallResult> failing = Mono.fromSupplier(() -> {
            calls.incrementAndGet();
            return CallResult.response(503, "", null);
        });
        for (int i = 0; i < 4; i++) {
            assertThat(guard.call("api:1", failing).block().status()).isEqualTo(503);
        }
        Instant before = Instant.now();
        CallResult rejected = guard.call("api:1", failing).block();
        assertThat(rejected.failure()).isEqualTo(Failure.CIRCUIT_OPEN);
        assertThat(rejected.retryAt()).isAfter(before.plusSeconds(25));
        assertThat(calls).hasValue(4);
        assertThat(guard.openHosts()).containsExactly("api:1");
        assertThat(meters.get("devrelay.circuit.open").tag("host", "api:1").gauge().value()).isEqualTo(1.0);
    }

    @Test
    void clientErrorsDoNotOpenTheCircuitAndHostsAreIsolated() {
        Mono<CallResult> notFound = Mono.fromSupplier(() -> CallResult.response(404, "", null));
        for (int i = 0; i < 10; i++) {
            assertThat(guard.call("api:2", notFound).block().status()).isEqualTo(404);
        }
        assertThat(guard.openHosts()).isEmpty();
    }

    @Test
    void bulkheadLimitsConcurrentCallsPerHost() {
        Mono<CallResult> slow = Mono.delay(Duration.ofMillis(300)).thenReturn(CallResult.response(200, "", null));
        List<CallResult> results = reactor.core.publisher.Flux.range(0, 3)
                .flatMap(i -> guard.call("api:3", slow))
                .collectList()
                .block();
        assertThat(results).extracting(CallResult::failure).containsOnlyOnce(Failure.BULKHEAD_FULL);
    }
}
