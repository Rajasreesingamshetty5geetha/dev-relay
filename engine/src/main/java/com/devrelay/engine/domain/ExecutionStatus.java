package com.devrelay.engine.domain;

import java.util.EnumMap;
import java.util.EnumSet;
import java.util.Map;
import java.util.Set;

public enum ExecutionStatus {
    PENDING,
    RUNNING,
    SUCCEEDED,
    COMPENSATING,
    FAILED,
    NEEDS_ATTENTION,
    CANCELLED;

    private static final Map<ExecutionStatus, Set<ExecutionStatus>> NEXT = new EnumMap<>(ExecutionStatus.class);

    static {
        NEXT.put(PENDING, EnumSet.of(RUNNING, CANCELLED));
        NEXT.put(RUNNING, EnumSet.of(SUCCEEDED, COMPENSATING, FAILED, CANCELLED));
        NEXT.put(COMPENSATING, EnumSet.of(FAILED, NEEDS_ATTENTION, CANCELLED));
        NEXT.put(FAILED, EnumSet.of(RUNNING));
        NEXT.put(NEEDS_ATTENTION, EnumSet.of(RUNNING, COMPENSATING, CANCELLED));
        NEXT.put(SUCCEEDED, EnumSet.noneOf(ExecutionStatus.class));
        NEXT.put(CANCELLED, EnumSet.noneOf(ExecutionStatus.class));
    }

    /** True when moving from this status to {@code next} is a legal transition. Staying put is always allowed. */
    public boolean canMoveTo(ExecutionStatus next) {
        return this == next || NEXT.get(this).contains(next);
    }

    public boolean isFinished() {
        return this == SUCCEEDED || this == FAILED || this == NEEDS_ATTENTION || this == CANCELLED;
    }
}
