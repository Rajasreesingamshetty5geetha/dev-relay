package com.devrelay.mock.config;

import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * Tunables for the simulated downstream services.
 *
 * @param latency            artificial latency added to every business call
 * @param hangMs             how long a TIMEOUT-mode call stalls before answering
 * @param defaultFailureRate failure rate used by FLAKY when none is supplied
 * @param allowedOrigins     browser origins allowed by CORS
 */
@ConfigurationProperties(prefix = "devrelay.mock")
public record MockProperties(
        @DefaultValue Latency latency,
        @DefaultValue("60000") long hangMs,
        @DefaultValue("0.5") double defaultFailureRate,
        @DefaultValue("http://localhost:5174") List<String> allowedOrigins) {

    public record Latency(@DefaultValue("50") long minMs, @DefaultValue("150") long maxMs) {
    }
}
