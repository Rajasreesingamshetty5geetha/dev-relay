package com.devrelay.mock.service;

import static org.assertj.core.api.Assertions.assertThat;

import com.devrelay.mock.config.MockProperties;
import com.devrelay.mock.domain.ServiceName;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import reactor.test.StepVerifier;

class BehaviourServiceTest {

    private final BehaviourService service = new BehaviourService(
            new MockProperties(new MockProperties.Latency(50, 150), 60_000, 0.5, List.of("http://localhost:5174")));

    @Test
    void normalCallsCarryArtificialLatencyWithinBounds() {
        CallContext call = new CallContext("payments.charge", "exec-1:payment:FORWARD");
        for (int i = 0; i < 5; i++) {
            Duration took = StepVerifier.create(service.beforeEffect(ServiceName.PAYMENTS, call))
                    .verifyComplete();
            assertThat(took).isBetween(Duration.ofMillis(45), Duration.ofMillis(1000));
        }
    }

    @Test
    void callContextExtractsExecutionAndStep() {
        assertThat(new CallContext("op", "e-1:payment:FORWARD").describe())
                .isEqualTo("executionId=e-1 stepId=payment kind=FORWARD");
        assertThat(new CallContext("op", null).describe()).contains("executionId=-");
    }
}
