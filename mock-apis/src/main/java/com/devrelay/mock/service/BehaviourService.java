package com.devrelay.mock.service;

import com.devrelay.mock.config.MockProperties;
import com.devrelay.mock.domain.Mode;
import com.devrelay.mock.domain.ServiceName;
import com.devrelay.mock.dto.BehaviourRequest;
import com.devrelay.mock.dto.BehaviourSetting;
import com.devrelay.mock.exception.MockException;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Mono;

/** Holds the switchable behaviour of each simulated service and applies it to calls. */
@Service
public class BehaviourService {

    private static final Logger log = LoggerFactory.getLogger(BehaviourService.class);
    private static final int RETRY_AFTER_SECONDS = 2;

    private final MockProperties properties;
    private final Map<ServiceName, BehaviourSetting> settings = new ConcurrentHashMap<>();

    public BehaviourService(MockProperties properties) {
        this.properties = properties;
        reset();
    }

    public BehaviourSetting update(BehaviourRequest request) {
        if (request.service() == null) {
            throw MockException.badRequest("service is required (payments, inventory, shipping, email)");
        }
        if (request.mode() == null) {
            throw MockException.badRequest("mode is required (NORMAL, FAIL, TIMEOUT, FLAKY, RATE_LIMIT)");
        }
        Double requested = request.failureRate();
        if (requested != null && (requested.isNaN() || requested < 0.0 || requested > 1.0)) {
            throw MockException.badRequest("failureRate must be between 0 and 1");
        }
        double rate = requested != null ? requested
                : request.mode() == Mode.FLAKY ? properties.defaultFailureRate() : 0.0;
        BehaviourSetting setting = new BehaviourSetting(request.service(), request.mode(), rate, Instant.now());
        settings.put(request.service(), setting);
        log.info("Behaviour changed service={} mode={} failureRate={}", setting.service().wireName(), setting.mode(),
                setting.failureRate());
        return setting;
    }

    public List<BehaviourSetting> all() {
        return Arrays.stream(ServiceName.values()).map(settings::get).toList();
    }

    public void reset() {
        for (ServiceName service : ServiceName.values()) {
            settings.put(service, BehaviourSetting.normal(service));
        }
    }

    /**
     * Applies artificial latency, then fails the call if the current mode says so.
     * Runs before the effect, so a rejected call never changes the ledger.
     */
    public Mono<Void> beforeEffect(ServiceName service, CallContext call) {
        BehaviourSetting setting = settings.get(service);
        Mono<Void> latency = latency();
        return switch (setting.mode()) {
            case NORMAL, TIMEOUT -> latency;
            case FAIL -> latency.then(Mono.error(() -> simulatedFailure(service, call, "FAIL")));
            case FLAKY -> latency.then(Mono.defer(() -> ThreadLocalRandom.current().nextDouble() < setting.failureRate()
                    ? Mono.error(simulatedFailure(service, call, "FLAKY"))
                    : Mono.empty()));
            case RATE_LIMIT -> latency.then(Mono.error(() -> rateLimited(service, call)));
        };
    }

    /** Stalls the answer when the service is in TIMEOUT mode. The effect has already been applied by then. */
    public Mono<Void> afterEffect(ServiceName service, CallContext call) {
        if (settings.get(service).mode() != Mode.TIMEOUT) {
            return Mono.empty();
        }
        log.info("Simulating timeout service={} op={} {} hangMs={}", service.wireName(), call.operation(),
                call.describe(), properties.hangMs());
        return Mono.delay(Duration.ofMillis(properties.hangMs())).then();
    }

    private Mono<Void> latency() {
        long min = Math.max(0, properties.latency().minMs());
        long max = Math.max(min, properties.latency().maxMs());
        long delay = max == min ? min : ThreadLocalRandom.current().nextLong(min, max + 1);
        return delay <= 0 ? Mono.empty() : Mono.delay(Duration.ofMillis(delay)).then();
    }

    private MockException simulatedFailure(ServiceName service, CallContext call, String reason) {
        log.info("Simulating failure service={} op={} {} reason={}", service.wireName(), call.operation(),
                call.describe(), reason);
        return new MockException(HttpStatus.INTERNAL_SERVER_ERROR, "SIMULATED_FAILURE",
                service.wireName() + " is in " + reason + " mode");
    }

    private MockException rateLimited(ServiceName service, CallContext call) {
        log.info("Simulating rate limit service={} op={} {}", service.wireName(), call.operation(), call.describe());
        return new MockException(HttpStatus.TOO_MANY_REQUESTS, "RATE_LIMITED",
                service.wireName() + " is rate limited, retry later", RETRY_AFTER_SECONDS);
    }
}
