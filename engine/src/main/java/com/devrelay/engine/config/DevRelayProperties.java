package com.devrelay.engine.config;

import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties(prefix = "devrelay")
public record DevRelayProperties(
        @DefaultValue("dev-key-123") String apiKey,
        @DefaultValue("http://localhost:8098") String publicBaseUrl,
        @DefaultValue("http://localhost:5174") List<String> corsOrigins,
        @DefaultValue Crypto crypto,
        @DefaultValue Scheduler scheduler,
        @DefaultValue Http http,
        @DefaultValue Resilience resilience,
        @DefaultValue Limits limits,
        @DefaultValue Sse sse) {

    public record Crypto(String key) {
    }

    public record Scheduler(
            @DefaultValue("true") boolean enabled,
            @DefaultValue("500") long pollMs,
            @DefaultValue("50") int batch,
            @DefaultValue("200") int concurrency,
            @DefaultValue("30s") Duration lease,
            @DefaultValue("5000") long reaperMs,
            String instanceId,
            @DefaultValue("20s") Duration drainTimeout) {
    }

    public record Http(
            @DefaultValue("500") int maxConnections,
            @DefaultValue("2000") int pendingAcquireMax,
            @DefaultValue("10000") long pendingAcquireTimeoutMs,
            @DefaultValue("2000") int connectTimeoutMs,
            @DefaultValue("1048576") int maxResponseBytes) {
    }

    public record Resilience(
            @DefaultValue("50") float failureRateThreshold,
            @DefaultValue("20") int slidingWindowSize,
            @DefaultValue("10") int minimumNumberOfCalls,
            @DefaultValue("10s") Duration waitInOpen,
            @DefaultValue("3") int halfOpenCalls,
            @DefaultValue("100") int bulkheadMaxConcurrent) {
    }

    public record Limits(
            @DefaultValue("20") int maxSteps,
            @DefaultValue("25000") int maxTimeoutMs,
            @DefaultValue("10") int maxAttempts,
            @DefaultValue("3600000") long maxBackoffMs) {
    }

    public record Sse(
            @DefaultValue("15s") Duration heartbeat,
            @DefaultValue("1000") int replayLimit,
            @DefaultValue("50") int snapshotExecutions) {
    }
}
