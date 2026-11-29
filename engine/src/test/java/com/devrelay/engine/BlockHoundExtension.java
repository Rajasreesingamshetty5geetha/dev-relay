package com.devrelay.engine;

import org.junit.jupiter.api.extension.BeforeAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import reactor.blockhound.BlockHound;

/**
 * Installs BlockHound once for the whole test JVM (registered through JUnit extension auto-detection), so any
 * blocking call on a non-blocking thread fails the test that triggered it.
 */
public class BlockHoundExtension implements BeforeAllCallback {

    static {
        BlockHound.install(builder -> builder
                // Console logging writes synchronously; it is test output, not engine behaviour.
                .allowBlockingCallsInside("ch.qos.logback.core.UnsynchronizedAppenderBase", "doAppend")
                .allowBlockingCallsInside("ch.qos.logback.core.AppenderBase", "doAppend")
                // Resilience4j guards its in-memory sliding window with a very short lock.
                .allowBlockingCallsInside("io.github.resilience4j.core.metrics.FixedSizeSlidingWindowMetrics", "record")
                .allowBlockingCallsInside("io.github.resilience4j.core.metrics.SlidingTimeWindowMetrics", "record"));
    }

    @Override
    public void beforeAll(ExtensionContext context) {
        // installation happens in the static initialiser
    }
}
