package org.example.frontendservice.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.IntConsumer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import tools.jackson.databind.json.JsonMapper;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BookInfoCacheTests {
    private final BookInfoCache cache = new BookInfoCache(new JsonMapper(), 512);

    @Test
    void missesAndRemovingMissingEntriesIsHarmless() {
        assertThat(cache.get(1)).isNull();
        assertThat(cache.remove(1)).isFalse();
    }

    @Test
    void storesIndependentEntriesAndReplacesAnExistingValue() {
        assertThat(cache.store(1, book("First"))).isTrue();
        assertThat(cache.store(2, book("Second"))).isTrue();
        assertThat(cache.store(1, book("Replacement"))).isTrue();
        assertThat(cache.get(1).getBody()).isEqualTo(book("Replacement").getBody());
        assertThat(cache.get(2).getBody()).isEqualTo(book("Second").getBody());
    }

    @Test
    void removesOneEntryAndCanClearTheEntireCache() {
        cache.store(1, book("First"));
        cache.store(2, book("Second"));
        assertThat(cache.remove(1)).isTrue();
        assertThat(cache.get(1)).isNull();
        assertThat(cache.get(2)).isNotNull();
        cache.clear();
        assertThat(cache.get(2)).isNull();
    }

    @Test
    void rejectsNonpositiveIdsAcrossOperations() {
        assertThatIllegalArgumentException().isThrownBy(() -> cache.get(0));
        assertThatIllegalArgumentException().isThrownBy(() -> cache.store(-1, book("Invalid key")));
        assertThatIllegalArgumentException().isThrownBy(() -> cache.remove(-1));
    }

    @Test
    void callerCannotMutateStoredBytesViaInputOrResult() {
        ResponseEntity<byte[]> original = book("Snapshot");
        assertThat(cache.store(1, original)).isTrue();
        original.getBody()[0] = '!';
        cache.get(1).getBody()[1] = '!';
        assertThat(cache.get(1).getBody()).isEqualTo(book("Snapshot").getBody());
        assertThat(cache.get(1).getHeaders().getContentType()).isEqualTo(MediaType.APPLICATION_JSON);
    }

    @Test
    void rejectsMissingBodiesNonJsonAndNonSuccessfulStatuses() {
        assertThat(cache.store(1, null)).isFalse();
        assertThat(cache.store(1, ResponseEntity.ok().build())).isFalse();
        assertThat(cache.store(1, ResponseEntity.ok().contentType(MediaType.TEXT_PLAIN)
                .body(book("Wrong media type").getBody()))).isFalse();
        for (int status : List.of(201, 404, 409, 500, 503, 504)) {
            assertThat(cache.store(1, ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                    .body(book("Wrong status").getBody()))).isFalse();
        }
        assertThat(cache.get(1)).isNull();
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "null", "{}",
            "{\"title\":\"Book\",\"quantity\":1}",
            "{\"title\":\"Book\",\"quantity\":-1,\"price\":5}",
            "{\"title\":\"Book\",\"quantity\":1.5,\"price\":5}",
            "{\"title\":\"Book\",\"quantity\":2147483648,\"price\":5}",
            "{\"title\":\"Book\",\"quantity\":1,\"price\":\"5\"}",
            "{\"title\":\"Book\",\"quantity\":1,\"price\":-5}",
            "{\"title\":\"Book\",\"quantity\":1,\"price\":1e999}",
            "{\"title\":\"Book\",\"quantity\":1,\"price\":5} {}",
            "{\"title\":\"Book\",\"quantity\":1,\"quantity\":2,\"price\":5}",
            "{\"id\":2,\"title\":\"Book\",\"quantity\":1,\"price\":5}",
            "{\"id\":null,\"title\":\"Book\",\"quantity\":1,\"price\":5}"})
    void rejectsMalformedOrInvalidBookWithoutReplacingAValidEntry(String json) {
        cache.store(1, book("Good"));
        assertThat(cache.store(1, json(json))).isFalse();
        assertThat(cache.get(1).getBody()).isEqualTo(book("Good").getBody());
    }

    @Test
    void acceptsAnExplicitMatchingIdAndPreservesAdditionalFields() {
        String payload = "{\"id\":1,\"title\":\"Book\",\"quantity\":0,\"price\":0,\"extra\":true}";
        assertThat(cache.store(1, json(payload))).isTrue();
        assertThat(cache.get(1).getBody()).isEqualTo(payload.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void concurrentReadersSeeCompleteSnapshotsAndConcurrentWritersKeepTheirEntries() throws Exception {
        ResponseEntity<byte[]> stable = book("Stable");
        cache.store(1, stable);
        simultaneously(8, worker -> {
            for (int i = 0; i < 50; i++) {
                int key = 2 + worker * 50 + i;
                assertThat(cache.store(key, stable)).isTrue();
                assertThat(cache.get(key).getBody()).isEqualTo(stable.getBody());
                assertThat(cache.get(1).getBody()).isEqualTo(stable.getBody());
            }
        });
        for (int key = 2; key < 402; key++) {
            assertThat(cache.get(key).getBody()).isEqualTo(stable.getBody());
        }
    }

    @Test
    void concurrentInsertionRemovalAndReadNeverExposePartialValues() throws Exception {
        ResponseEntity<byte[]> a = book("First");
        ResponseEntity<byte[]> b = book("Second");
        simultaneously(6, worker -> {
            for (int i = 0; i < 100; i++) {
                switch (worker % 3) {
                    case 0 -> cache.store(1, worker == 0 ? a : b);
                    case 1 -> cache.remove(1);
                    default -> {
                        var current = cache.get(1);
                        if (current != null) {
                            assertThat(new String(current.getBody(), StandardCharsets.UTF_8))
                                    .isIn(new String(a.getBody(), StandardCharsets.UTF_8),
                                            new String(b.getBody(), StandardCharsets.UTF_8));
                        }
                    }
                }
            }
        });
        assertThat(cache.store(1, a)).isTrue();
        assertThat(cache.get(1).getBody()).isEqualTo(a.getBody());
    }

    @Test
    void accessOrderEvictsTheLeastRecentlyUsedValue() {
        var bounded = new BookInfoCache(new JsonMapper(), 2);
        bounded.store(1, book("First"));
        bounded.store(2, book("Second"));
        assertThat(bounded.get(1)).isNotNull();
        bounded.store(3, book("Third"));
        assertThat(bounded.get(2)).isNull();
        assertThat(bounded.get(1)).isNotNull();
        assertThat(bounded.get(3)).isNotNull();
        assertThat(bounded.metricsSnapshot().evictions()).isEqualTo(1);
        assertThat(bounded.metricsSnapshot().entries()).isEqualTo(2);
    }

    @Test
    void concurrentInsertionMaintainsCapacityAndExactQuiescentCounts() throws Exception {
        var bounded = new BookInfoCache(new JsonMapper(), 8);
        var payload = book("Concurrent");
        simultaneously(8, worker -> {
            for (int i = 0; i < 50; i++) {
                assertThat(bounded.store(worker * 50 + i + 1, payload)).isTrue();
                assertThat(bounded.metricsSnapshot().entries()).isLessThanOrEqualTo(8);
            }
        });
        var metrics = bounded.metricsSnapshot();
        assertThat(metrics.insertions()).isEqualTo(400);
        assertThat(metrics.evictions()).isEqualTo(392);
        assertThat(metrics.entries()).isEqualTo(8);
        assertThat(metrics.hitRatio()).isZero();
    }

    private static ResponseEntity<byte[]> book(String title) {
        return json("{\"title\":\"" + title + "\",\"quantity\":1,\"price\":5.25}");
    }

    private static ResponseEntity<byte[]> json(String body) {
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON).body(body.getBytes(StandardCharsets.UTF_8));
    }

    private static void simultaneously(int number, IntConsumer action) throws Exception {
        var pool = Executors.newFixedThreadPool(number);
        var ready = new CountDownLatch(number);
        var start = new CountDownLatch(1);
        List<Future<?>> work = new ArrayList<>();
        try {
            for (int worker = 0; worker < number; worker++) {
                int index = worker;
                work.add(pool.submit(() -> {
                    ready.countDown();
                    assertThat(start.await(5, SECONDS)).isTrue();
                    action.accept(index);
                    return null;
                }));
            }
            assertThat(ready.await(5, SECONDS)).isTrue();
            start.countDown();
            for (Future<?> future : work) {
                future.get(10, SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }
}
