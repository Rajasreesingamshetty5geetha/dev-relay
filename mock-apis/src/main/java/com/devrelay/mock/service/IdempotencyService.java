package com.devrelay.mock.service;

import com.devrelay.mock.dto.StoredResponse;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Remembers the first successful response for each (operation, Idempotency-Key) pair and replays it,
 * so a repeated call never repeats the effect. Error answers are not stored, so a later retry can still succeed.
 */
@Service
public class IdempotencyService {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyService.class);

    private final Map<String, StoredResponse> responses = new ConcurrentHashMap<>();
    private final AtomicInteger duplicatesPrevented = new AtomicInteger();

    public IdempotencyService(MeterRegistry registry) {
        Gauge.builder("mock.idempotency.duplicates.prevented", duplicatesPrevented, AtomicInteger::get)
                .description("Repeated calls answered from the idempotency store instead of re-applying the effect")
                .register(registry);
        Gauge.builder("mock.idempotency.keys", responses, Map::size)
                .description("Idempotency keys currently stored")
                .register(registry);
    }

    public record Outcome(StoredResponse response, boolean replayed) {
    }

    /**
     * Runs the effect at most once per key. The effect must be fast and non-blocking: it runs inside the
     * map's atomic compute, so concurrent duplicates wait for and then share the first result.
     */
    public Outcome execute(CallContext call, Supplier<StoredResponse> effect) {
        String key = call.idempotencyKey();
        if (key == null || key.isBlank()) {
            return new Outcome(effect.get(), false);
        }
        boolean[] applied = {false};
        StoredResponse response = responses.computeIfAbsent(call.operation() + "|" + key, ignored -> {
            applied[0] = true;
            return effect.get();
        });
        if (!applied[0]) {
            int total = duplicatesPrevented.incrementAndGet();
            log.info("Replayed stored response op={} {} duplicatesPrevented={}", call.operation(), call.describe(),
                    total);
        }
        return new Outcome(response, !applied[0]);
    }

    public int duplicatesPrevented() {
        return duplicatesPrevented.get();
    }

    public void reset() {
        responses.clear();
        duplicatesPrevented.set(0);
    }
}
