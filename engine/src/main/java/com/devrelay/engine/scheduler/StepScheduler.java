package com.devrelay.engine.scheduler;

import com.devrelay.engine.config.DevRelayProperties;
import com.devrelay.engine.domain.ClaimedRun;
import com.devrelay.engine.executor.StepExecutor;
import com.devrelay.engine.service.ExecutionService;
import com.devrelay.engine.service.ExecutionStateService;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/**
 * Polls for due step runs, claims them with a lease and executes them with bounded concurrency. A second loop
 * returns runs whose lease expired (their instance died) to the queue.
 */
@Component
public class StepScheduler {

    private static final Logger log = LoggerFactory.getLogger(StepScheduler.class);

    private record Batch(List<ClaimedRun> runs, boolean full) {
    }

    private final DevRelayProperties.Scheduler config;
    private final ExecutionStateService state;
    private final StepExecutor executor;
    private final ExecutionService executions;
    private final MeterRegistry meters;
    private final String instanceId;
    private final Timer schedulingDelay;
    private final AtomicInteger inFlight = new AtomicInteger();

    private volatile boolean accepting;
    private Disposable loop;
    private Disposable maintenance;

    @Autowired
    public StepScheduler(DevRelayProperties props, ExecutionStateService state, StepExecutor executor,
                         ExecutionService executions, MeterRegistry meters) {
        this(props.scheduler(), state, executor, executions, meters, instanceId(props.scheduler().instanceId()));
    }

    private StepScheduler(DevRelayProperties.Scheduler config, ExecutionStateService state, StepExecutor executor,
                          ExecutionService executions, MeterRegistry meters, String instanceId) {
        this.config = config;
        this.state = state;
        this.executor = executor;
        this.executions = executions;
        this.meters = meters;
        this.instanceId = instanceId;
        this.schedulingDelay = Timer.builder("devrelay.scheduling.delay")
                .description("Time from a step run becoming due to it being started")
                .register(meters);
    }

    /** A second scheduler sharing every dependency but with its own identity, as another instance would be. */
    public StepScheduler withInstanceId(String otherInstanceId) {
        return new StepScheduler(config, state, executor, executions, meters, otherInstanceId);
    }

    private static String instanceId(String configured) {
        if (configured != null && !configured.isBlank()) {
            return configured;
        }
        return "engine-" + ProcessHandle.current().pid() + "-" + UUID.randomUUID().toString().substring(0, 8);
    }

    public String instanceId() {
        return instanceId;
    }

    public int inFlight() {
        return inFlight.get();
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        if (config.enabled()) {
            start();
        }
    }

    public synchronized void start() {
        if (loop != null && !loop.isDisposed()) {
            return;
        }
        accepting = true;
        loop = Flux.interval(Duration.ofMillis(config.pollMs()))
                .onBackpressureDrop()
                .concatMap(tick -> drain(), 1)
                .flatMap(this::process, config.concurrency())
                .subscribe(v -> { }, e -> log.error("Scheduler {} loop terminated", instanceId, e));
        maintenance = Flux.interval(Duration.ofMillis(config.reaperMs()))
                .onBackpressureDrop()
                .concatMap(tick -> state.releaseExpiredLeases()
                        .then(executions.refreshRetryBacklog())
                        .onErrorResume(e -> {
                            log.warn("Scheduler {} maintenance failed: {}", instanceId, e.toString());
                            return Mono.empty();
                        }), 1)
                .subscribe();
        log.info("Scheduler {} started (poll {} ms, batch {}, concurrency {}, lease {})", instanceId,
                config.pollMs(), config.batch(), config.concurrency(), config.lease());
    }

    /** Stops claiming, waits for in-flight runs to finish (up to the drain timeout), then stops the loops. */
    public Mono<Void> stop() {
        return Mono.defer(() -> {
            accepting = false;
            return Flux.interval(Duration.ZERO, Duration.ofMillis(25))
                    .filter(i -> inFlight.get() == 0)
                    .next()
                    .timeout(config.drainTimeout(), Mono.just(-1L))
                    .doOnNext(result -> {
                        if (result < 0) {
                            log.warn("Scheduler {} stopped with {} run(s) still in flight", instanceId, inFlight.get());
                        }
                    })
                    .then(Mono.fromRunnable(this::disposeLoops));
        });
    }

    @PreDestroy
    public void shutdown() {
        if (loop != null && !loop.isDisposed()) {
            stop().block(config.drainTimeout().plusSeconds(2));
        }
    }

    private synchronized void disposeLoops() {
        if (loop != null) {
            loop.dispose();
        }
        if (maintenance != null) {
            maintenance.dispose();
        }
        log.info("Scheduler {} stopped", instanceId);
    }

    private Flux<ClaimedRun> drain() {
        return claimOnce()
                .expand(batch -> batch.full() ? claimOnce() : Mono.empty())
                .concatMapIterable(Batch::runs);
    }

    private Mono<Batch> claimOnce() {
        return Mono.defer(() -> {
            if (!accepting) {
                return Mono.empty();
            }
            int n = Math.min(config.batch(), config.concurrency() - inFlight.get());
            if (n <= 0) {
                return Mono.empty();
            }
            return state.claimDue(n, instanceId, config.lease())
                    .collectList()
                    .doOnNext(runs -> {
                        inFlight.addAndGet(runs.size());
                        runs.forEach(this::recordDelay);
                    })
                    .map(runs -> new Batch(runs, runs.size() == n))
                    .onErrorResume(e -> {
                        log.warn("Scheduler {} could not claim runs: {}", instanceId, e.toString());
                        return Mono.empty();
                    });
        });
    }

    private Mono<Void> process(ClaimedRun claimed) {
        return executor.execute(claimed)
                .onErrorResume(e -> Mono.empty())
                .doFinally(signal -> inFlight.decrementAndGet());
    }

    private void recordDelay(ClaimedRun claimed) {
        if (claimed.run().nextRunAt() != null && claimed.claimedAt() != null) {
            Duration delay = Duration.between(claimed.run().nextRunAt(), claimed.claimedAt());
            schedulingDelay.record(delay.isNegative() ? Duration.ZERO : delay);
        }
    }
}
