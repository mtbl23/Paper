package io.papermc.paper.optcheck;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lab only helper for the {@code -Dopt.<name>.check=true} modes, which run the old and the new code path on the same input.
 * Counts how often each comparison ran (so a check that never ran is visible) and fails hard on a difference.
 */
public final class OptCheck {

    private static final Logger LOGGER = LoggerFactory.getLogger("OptCheck");
    private static final ConcurrentHashMap<String, AtomicLong> COUNTS = new ConcurrentHashMap<>();

    private OptCheck() {
    }

    /** Counts one comparison and logs the count at every power of two. */
    public static void count(final String name) {
        final long count = COUNTS.computeIfAbsent(name, key -> new AtomicLong()).incrementAndGet();
        if ((count & (count - 1)) == 0) {
            LOGGER.info("{}: {}", name, count);
        }
    }

    public static void fail(final String name, final String detail) {
        final IllegalStateException failure = new IllegalStateException("MISMATCH " + name + ": " + detail);
        LOGGER.error("MISMATCH {}", name, failure);
        throw failure;
    }
}
