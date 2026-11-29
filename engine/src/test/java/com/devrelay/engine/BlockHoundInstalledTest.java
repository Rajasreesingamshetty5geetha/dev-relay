package com.devrelay.engine;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Duration;
import org.junit.jupiter.api.Test;
import reactor.core.publisher.Mono;
import reactor.core.scheduler.Schedulers;
import reactor.test.StepVerifier;

class BlockHoundInstalledTest {

    @Test
    void blockingOnAParallelThreadIsRejected() {
        Mono<Long> blocking = Mono.delay(Duration.ofMillis(1))
                .publishOn(Schedulers.parallel())
                .doOnNext(i -> {
                    try {
                        Thread.sleep(5);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                });
        StepVerifier.create(blocking)
                .expectErrorSatisfies(e -> assertThat(e).hasMessageContaining("Blocking call"))
                .verify(Duration.ofSeconds(5));
    }
}
