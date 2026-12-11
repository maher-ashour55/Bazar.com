package org.example.frontendservice.Service;

import java.util.concurrent.atomic.LongAdder;

/** Process-local counters. A snapshot is intended for observation, not coordination. */
public final class CacheMetrics {
    final LongAdder hits = new LongAdder();
    final LongAdder misses = new LongAdder();
    final LongAdder insertions = new LongAdder();
    final LongAdder invalidations = new LongAdder();
    final LongAdder evictions = new LongAdder();
    final LongAdder backendRequests = new LongAdder();
    final LongAdder disabledBypasses = new LongAdder();
    final LongAdder staleResponses = new LongAdder();
    final LongAdder coordinationRejections = new LongAdder();
    final LongAdder duplicateInvalidations = new LongAdder();
    final LongAdder backendNanos = new LongAdder();
    final LongAdder invalidationNanos = new LongAdder();

    Snapshot snapshot(int entries) {
        long hitCount = hits.sum();
        long missCount = misses.sum();
        double attempts = (double) hitCount + missCount;
        return new Snapshot(hitCount, missCount, insertions.sum(), invalidations.sum(), evictions.sum(), entries,
                backendRequests.sum(), disabledBypasses.sum(), staleResponses.sum(), coordinationRejections.sum(),
                duplicateInvalidations.sum(), backendNanos.sum(), invalidationNanos.sum(),
                attempts == 0 ? 0 : hitCount / attempts);
    }

    public record Snapshot(long hits, long misses, long insertions, long invalidations, long evictions,
                           int entries, long backendRequests, long disabledBypasses, long staleResponses,
                           long coordinationRejections, long duplicateInvalidations, long backendNanos,
                           long invalidationNanos, double hitRatio) { }
}
