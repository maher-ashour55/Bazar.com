package org.example.frontendservice.Service;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.stream.Collectors;

import org.junit.jupiter.api.Test;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RoundRobinSelectorTests {
    private static final URI FIRST = URI.create("http://first.test");
    private static final URI SECOND = URI.create("http://second.test");
    private static final URI THIRD = URI.create("http://third.test");

    @Test
    void singleReplicaIsAlwaysSelected() {
        assertThat(select(new RoundRobinSelector(List.of(FIRST)), 5)).containsOnly(FIRST);
    }

    @Test
    void twoReplicasAlternateAcrossWraparound() {
        assertThat(select(new RoundRobinSelector(List.of(FIRST, SECOND)), 6))
                .containsExactly(FIRST, SECOND, FIRST, SECOND, FIRST, SECOND);
    }

    @Test
    void threeReplicasRotateAcrossMultipleCycles() {
        assertThat(select(new RoundRobinSelector(List.of(FIRST, SECOND, THIRD)), 10))
                .containsExactly(FIRST, SECOND, THIRD, FIRST, SECOND, THIRD, FIRST, SECOND, THIRD, FIRST);
    }

    @Test
    void selectorsHaveIndependentState() {
        var catalog = new RoundRobinSelector(List.of(FIRST, SECOND));
        var order = new RoundRobinSelector(List.of(SECOND, THIRD));

        assertThat(catalog.next()).isEqualTo(FIRST);
        assertThat(order.next()).isEqualTo(SECOND);
        assertThat(order.next()).isEqualTo(THIRD);
        assertThat(catalog.next()).isEqualTo(SECOND);
    }

    @Test
    void emptyReplicaListIsRejected() {
        assertThatIllegalArgumentException().isThrownBy(() -> new RoundRobinSelector(List.of()));
    }

    @Test
    void concurrentSelectionIsBalancedAndContainsOnlyConfiguredReplicas() throws Exception {
        var selector = new RoundRobinSelector(List.of(FIRST, SECOND, THIRD));
        var workers = Executors.newFixedThreadPool(8);
        var ready = new CountDownLatch(8);
        var start = new CountDownLatch(1);
        List<Future<List<URI>>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < 8; i++) {
                futures.add(workers.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, SECONDS)).isTrue();
                    return select(selector, 150);
                }));
            }
            assertThat(ready.await(5, SECONDS)).isTrue();
            start.countDown();
            List<URI> selected = new ArrayList<>();
            for (Future<List<URI>> future : futures) {
                selected.addAll(future.get(5, SECONDS));
            }
            Map<URI, Long> counts = selected.stream().collect(Collectors.groupingBy(uri -> uri, Collectors.counting()));
            assertThat(counts).isEqualTo(Map.of(FIRST, 400L, SECOND, 400L, THIRD, 400L));
            System.out.printf("Concurrent selector: requests=%d first=%d second=%d third=%d%n",
                    selected.size(), counts.get(FIRST), counts.get(SECOND), counts.get(THIRD));
        } finally {
            workers.shutdownNow();
        }
    }

    private static List<URI> select(RoundRobinSelector selector, int count) {
        List<URI> selected = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            selected.add(selector.next());
        }
        return selected;
    }
}
