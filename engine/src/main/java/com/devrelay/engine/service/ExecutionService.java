package com.devrelay.engine.service;

import com.devrelay.engine.domain.Attempt;
import com.devrelay.engine.domain.Execution;
import com.devrelay.engine.domain.ExecutionStatus;
import com.devrelay.engine.dto.ExecutionDetail;
import com.devrelay.engine.dto.StatsView;
import com.devrelay.engine.exception.ApiException;
import com.devrelay.engine.executor.HostGuard;
import com.devrelay.engine.repository.ExecutionRepository;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.stream.Collectors;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Read side for executions, plus the stats endpoint and the retry-backlog gauge. */
@Service
public class ExecutionService {

    private static final int MAX_LIST = 200;
    private static final int DETAIL_EVENTS = 500;

    private final ExecutionRepository repo;
    private final HostGuard hostGuard;
    private final AtomicLong retryBacklog = new AtomicLong();

    public ExecutionService(ExecutionRepository repo, HostGuard hostGuard, MeterRegistry meters) {
        this.repo = repo;
        this.hostGuard = hostGuard;
        Gauge.builder("devrelay.retry.backlog", retryBacklog, AtomicLong::get)
                .description("Step runs waiting for a retry")
                .register(meters);
    }

    public Mono<Execution> find(UUID id) {
        return repo.find(id).switchIfEmpty(Mono.error(ApiException.notFound("Execution " + id + " not found")));
    }

    public Flux<Execution> list(UUID workflowId, ExecutionStatus status, Instant before, Integer limit) {
        int n = limit == null ? 50 : Math.max(1, Math.min(MAX_LIST, limit));
        return repo.list(workflowId, status, before, n);
    }

    public Mono<ExecutionDetail> detail(UUID id) {
        return find(id).flatMap(exec -> repo.runsForExecution(id).collectList()
                .zipWith(repo.attemptsForExecution(id).collectList())
                .zipWith(repo.eventsForExecution(id, 0, DETAIL_EVENTS).collectList())
                .map(t -> {
                    Map<UUID, List<Attempt>> byRun = t.getT1().getT2().stream()
                            .collect(Collectors.groupingBy(Attempt::stepRunId, LinkedHashMap::new, Collectors.toList()));
                    List<ExecutionDetail.StepDetail> steps = t.getT1().getT1().stream()
                            .map(r -> new ExecutionDetail.StepDetail(r, byRun.getOrDefault(r.id(), List.of())))
                            .toList();
                    return new ExecutionDetail(exec, steps, t.getT2());
                }));
    }

    public Mono<StatsView> stats() {
        return repo.countByStatus()
                .zipWith(repo.countRetryBacklog())
                .map(t -> {
                    Map<String, Long> byStatus = new LinkedHashMap<>();
                    for (ExecutionStatus s : ExecutionStatus.values()) {
                        byStatus.put(s.name(), t.getT1().getOrDefault(s.name(), 0L));
                    }
                    retryBacklog.set(t.getT2());
                    return new StatsView(byStatus, t.getT2(), hostGuard.openHosts());
                });
    }

    public Mono<Long> refreshRetryBacklog() {
        return repo.countRetryBacklog().doOnNext(retryBacklog::set);
    }
}
