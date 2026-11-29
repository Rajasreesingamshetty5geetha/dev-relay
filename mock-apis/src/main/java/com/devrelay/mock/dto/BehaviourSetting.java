package com.devrelay.mock.dto;

import com.devrelay.mock.domain.Mode;
import com.devrelay.mock.domain.ServiceName;
import java.time.Instant;

public record BehaviourSetting(ServiceName service, Mode mode, double failureRate, Instant updatedAt) {

    public static BehaviourSetting normal(ServiceName service) {
        return new BehaviourSetting(service, Mode.NORMAL, 0.0, Instant.now());
    }
}
