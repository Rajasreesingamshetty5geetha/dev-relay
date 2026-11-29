package com.devrelay.engine.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

public enum StepStatus {
    WAITING,
    RUNNING,
    RETRY_SCHEDULED,
    SUCCEEDED,
    FAILED,
    SKIPPED;

    private static final Map<StepStatus, Set<StepStatus>> NEXT = new EnumMap<>(StepStatus.class);

    static {
        NEXT.put(WAITING, EnumSet.of(RUNNING, SKIPPED));
        NEXT.put(RUNNING, EnumSet.of(SUCCEEDED, FAILED, RETRY_SCHEDULED, SKIPPED));
        NEXT.put(RETRY_SCHEDULED, EnumSet.of(RUNNING, SKIPPED));
        NEXT.put(SUCCEEDED, EnumSet.noneOf(StepStatus.class));
        NEXT.put(FAILED, EnumSet.noneOf(StepStatus.class));
        NEXT.put(SKIPPED, EnumSet.noneOf(StepStatus.class));
    }

    public boolean canMoveTo(StepStatus next) {
        return NEXT.get(this).contains(next);
    }

    public boolean isFinished() {
        return this == SUCCEEDED || this == FAILED || this == SKIPPED;
    }
}
