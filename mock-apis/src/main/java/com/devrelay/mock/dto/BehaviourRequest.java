package com.devrelay.mock.dto;

import com.devrelay.mock.domain.Mode;
import com.devrelay.mock.domain.ServiceName;

public record BehaviourRequest(ServiceName service, Mode mode, Double failureRate) {
}
