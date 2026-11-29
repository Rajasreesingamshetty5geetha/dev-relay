package com.devrelay.mock.domain;

/** How a simulated service behaves on its next calls. */
public enum Mode {
    /** Answers normally. */
    NORMAL,
    /** Always answers 500 without applying the effect. */
    FAIL,
    /** Applies the effect, then stalls far beyond any sensible client timeout. */
    TIMEOUT,
    /** Answers 500 (without applying the effect) with probability failureRate. */
    FLAKY,
    /** Always answers 429 with Retry-After: 2. */
    RATE_LIMIT
}
