package org.example.frontendservice.Service;

import java.net.URI;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

final class RoundRobinSelector {
    private final List<URI> replicas;
    private final AtomicInteger nextIndex = new AtomicInteger();

    RoundRobinSelector(List<URI> replicas) {
        this.replicas = List.copyOf(replicas);
        if (this.replicas.isEmpty()) {
            throw new IllegalArgumentException("Round-robin requires at least one replica");
        }
    }

    URI next() {
        int lastIndex = replicas.size() - 1;
        // Reserve a slot atomically and wrap at the last index without an overflowing counter.
        int selected = nextIndex.getAndUpdate(index -> index == lastIndex ? 0 : index + 1);
        return replicas.get(selected);
    }
}
