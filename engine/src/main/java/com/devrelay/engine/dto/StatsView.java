package com.devrelay.engine.dto;

import java.util.List;
import java.util.Map;

public record StatsView(Map<String, Long> executionsByStatus, long retryBacklog, List<String> openCircuits) {
}
