package com.devrelay.engine.executor;

import com.devrelay.engine.config.DevRelayProperties;
import io.github.resilience4j.bulkhead.Bulkhead;
import io.github.resilience4j.bulkhead.BulkheadConfig;
import io.github.resilience4j.bulkhead.BulkheadFullException;
import io.github.resilience4j.bulkhead.BulkheadRegistry;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import io.github.resilience4j.circuitbreaker.CircuitBreakerRegistry;
import io.github.resilience4j.reactor.bulkhead.operator.BulkheadOperator;
import io.github.resilience4j.reactor.circuitbreaker.operator.CircuitBreakerOperator;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/** A circuit breaker and a bulkhead per target host, applied with the Resilience4j reactor operators. */
@Component
public class HostGuard {

    private static final Logger log = LoggerFactory.getLogger(HostGuard.class);

    private final CircuitBreakerRegistry breakerRegistry;
    private final BulkheadRegistry bulkheadRegistry;
    private final Map<String, CircuitBreaker> breakers = new ConcurrentHashMap<>();
    private final Map<String, Instant> openedAt = new ConcurrentHashMap<>();
    private final MeterRegistry meters;
    private final Duration waitInOpen;

    public HostGuard(DevRelayProperties props, MeterRegistry meters) {
        DevRelayProperties.Resilience r = props.resilience();
        this.meters = meters;
        this.waitInOpen = r.waitInOpen();
        this.breakerRegistry = CircuitBreakerRegistry.of(CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(r.slidingWindowSize())
                .minimumNumberOfCalls(r.minimumNumberOfCalls())
                .failureRateThreshold(r.failureRateThreshold())
                .waitDurationInOpenState(r.waitInOpen())
                .permittedNumberOfCallsInHalfOpenState(r.halfOpenCalls())
                .recordException(e -> e instanceof HostFailure)
                .build());
        this.bulkheadRegistry = BulkheadRegistry.of(BulkheadConfig.custom()
                .maxConcurrentCalls(r.bulkheadMaxConcurrent())
                .maxWaitDuration(Duration.ZERO)
                .build());
    }

    public static String hostKey(URI uri) {
        String host = uri.getHost() == null ? "unknown" : uri.getHost();
        return uri.getPort() < 0 ? host : host + ":" + uri.getPort();
    }

    /** Runs {@code call} under the host's breaker and bulkhead. Rejections come back as CIRCUIT_OPEN / BULKHEAD_FULL. */
    public Mono<CallResult> call(String host, Mono<CallResult> call) {
        CircuitBreaker breaker = breaker(host);
        Bulkhead bulkhead = bulkheadRegistry.bulkhead(host);
        return call
                .flatMap(r -> r.countsAsHostFailure() ? Mono.<CallResult>error(new HostFailure(r)) : Mono.just(r))
                .transformDeferred(CircuitBreakerOperator.of(breaker))
                .transformDeferred(BulkheadOperator.of(bulkhead))
                .onErrorResume(HostFailure.class, f -> Mono.just(f.result))
                .onErrorResume(CallNotPermittedException.class, e -> Mono.just(CallResult.circuitOpen(retryAt(host, breaker))))
                .onErrorResume(BulkheadFullException.class, e -> Mono.just(CallResult.bulkheadFull()));
    }

    public List<String> openHosts() {
        return breakers.entrySet().stream()
                .filter(e -> isOpen(e.getValue()))
                .map(Map.Entry::getKey)
                .sorted()
                .toList();
    }

    private CircuitBreaker breaker(String host) {
        return breakers.computeIfAbsent(host, h -> {
            CircuitBreaker cb = breakerRegistry.circuitBreaker(h);
            cb.getEventPublisher().onStateTransition(event -> {
                CircuitBreaker.State to = event.getStateTransition().getToState();
                if (to == CircuitBreaker.State.OPEN || to == CircuitBreaker.State.FORCED_OPEN) {
                    openedAt.put(h, Instant.now());
                }
                log.info("Circuit for host {} moved {}", h, event.getStateTransition());
            });
            Gauge.builder("devrelay.circuit.open", cb, c -> isOpen(c) ? 1 : 0)
                    .description("1 while the circuit breaker for the host is open")
                    .tag("host", h)
                    .register(meters);
            return cb;
        });
    }

    private static boolean isOpen(CircuitBreaker cb) {
        return cb.getState() == CircuitBreaker.State.OPEN || cb.getState() == CircuitBreaker.State.FORCED_OPEN;
    }

    /** When the breaker will next let a trial call through. */
    private Instant retryAt(String host, CircuitBreaker cb) {
        Instant now = Instant.now();
        Instant earliest = now.plusMillis(100);
        if (cb.getState() == CircuitBreaker.State.OPEN) {
            Instant opened = openedAt.get(host);
            Instant halfOpen = opened == null ? now.plus(waitInOpen) : opened.plus(waitInOpen);
            return halfOpen.isAfter(earliest) ? halfOpen : earliest;
        }
        return now.plusSeconds(1);
    }

    /** Carries a failed result through the breaker so it is recorded as an error, then unwrapped again. */
    private static final class HostFailure extends RuntimeException {
        private final transient CallResult result;

        HostFailure(CallResult result) {
            super("host failure", null, false, false);
            this.result = result;
        }
    }
}
