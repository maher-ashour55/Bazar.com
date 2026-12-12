package dos.catalogserver;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import dos.catalogserver.Service.CatalogWrites;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogHardeningTests {
    @TempDir Path directory;

    @Test
    void administrativeWriteSerializesAgainstPurchasesOnSameAndDifferentBooks() throws Exception {
        int primaryPort = CatalogFixture.availablePort();
        String primaryUrl = CatalogFixture.origin(primaryPort);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var competingRequests = new CountDownLatch(2);
        var tasks = Executors.newFixedThreadPool(3);
        UUID update = UUID.randomUUID();
        try (var proxy = new ProtocolStub();
             var secondary = new CatalogFixture(directory.resolve("secondary.db"), 0,
                     "--REPLICA_ID=catalog-2", "--COORDINATOR_BASE_URL=" + primaryUrl, "--PEER_BASE_URL=" + primaryUrl);
             var primary = new CatalogFixture(directory.resolve("primary.db"), primaryPort,
                     "--COORDINATOR_BASE_URL=" + primaryUrl, "--PEER_BASE_URL=" + proxy.origin(),
                     "--HTTP_INTERNAL_TIMEOUT_MS=5000", "--CATALOG_RECOVERY_DELAY_MS=60000")) {
            proxy.on("/internal/catalog/operations/", exchange -> {
                UUID operation = UUID.fromString(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                if (operation.equals(update)) {
                    entered.countDown();
                    await(release);
                }
                var reply = secondary.apply(operation, operation, ProtocolStub.body(exchange).toString());
                ProtocolStub.send(exchange, reply.status(), reply.body());
            });
            var admin = tasks.submit(() -> primary.update(2, update, "{\"quantity\":1,\"price\":19.25}"));
            try {
                await(entered);
                assertThat(primary.get("/api/catalog/info/2").status()).isEqualTo(503);
                assertThat(primary.get("/api/catalog/info/3").status()).isEqualTo(200);
                var sameBook = tasks.submit(() -> {
                    competingRequests.countDown();
                    return secondary.decrement(2, UUID.randomUUID());
                });
                var anotherBook = tasks.submit(() -> {
                    competingRequests.countDown();
                    return primary.decrement(3, UUID.randomUUID());
                });
                await(competingRequests);
                assertThat(admin.isDone()).isFalse();
                release.countDown();
                for (var result : List.of(admin, sameBook, anotherBook)) {
                    assertThat(result.get(8, TimeUnit.SECONDS).status()).isEqualTo(200);
                }
            } finally {
                release.countDown();
            }
            assertThat(primary.stock(2)).isZero();
            assertThat(primary.stock(3)).isEqualTo(6);
            for (String query : List.of("SELECT * FROM books ORDER BY id",
                                        "SELECT * FROM catalog_versions ORDER BY book_id")) {
                assertThat(primary.db.queryForList(query)).isEqualTo(secondary.db.queryForList(query));
            }
            assertThat(primary.db.queryForObject("SELECT version FROM catalog_versions WHERE book_id=2", Long.class))
                    .isEqualTo(2);
            assertThat(primary.db.queryForObject("SELECT price FROM books WHERE id=2", Double.class))
                    .isEqualTo(19.25);
        } finally {
            release.countDown();
            tasks.shutdownNow();
        }
    }

    @Test
    void aBlockedPeerBoundsGateWaitingForAnUnrelatedWrite() throws Exception {
        int primaryPort = CatalogFixture.availablePort();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var tasks = Executors.newFixedThreadPool(2);
        UUID waitingKey = UUID.randomUUID();
        try (var peer = new ProtocolStub();
             var primary = new CatalogFixture(directory.resolve("bounded.db"), primaryPort,
                     "--COORDINATOR_BASE_URL=" + CatalogFixture.origin(primaryPort), "--PEER_BASE_URL=" + peer.origin(),
                     "--HTTP_INTERNAL_TIMEOUT_MS=6000", "--CATALOG_RECOVERY_DELAY_MS=60000")) {
            peer.on("/internal/catalog/operations/", exchange -> {
                entered.countDown();
                await(release);
                ProtocolStub.send(exchange, 200, Map.of("operationId",
                        exchange.getRequestHeaders().getFirst("Idempotency-Key"), "state", "APPLIED"));
            });
            var first = tasks.submit(() -> primary.decrement(2, UUID.randomUUID()));
            try {
                await(entered);
                var second = tasks.submit(() -> primary.decrement(3, waitingKey)).get(5, TimeUnit.SECONDS);
                assertThat(second.status()).isEqualTo(503);
                assertThat(second.body().path("operationId").stringValue()).isEqualTo(waitingKey.toString());
                assertThat(primary.stock(3)).isEqualTo(7);
                assertThat(first.isDone()).isFalse();
            } finally {
                release.countDown();
            }
            assertThat(first.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
            assertThat(primary.decrement(3, waitingKey).status()).isEqualTo(200);
            assertThat(primary.stock(3)).isEqualTo(6);
        } finally {
            release.countDown();
            tasks.shutdownNow();
        }
    }

    @Test
    void recoveryExhaustionKeepsJournalPendingUntilExplicitSameKeyReplay() throws Exception {
        int primaryPort = CatalogFixture.availablePort();
        String primaryUrl = CatalogFixture.origin(primaryPort);
        var available = new AtomicBoolean();
        var attempts = new AtomicInteger();
        UUID key = UUID.randomUUID();
        try (var proxy = new ProtocolStub();
             var secondary = new CatalogFixture(directory.resolve("second.db"), 0,
                     "--REPLICA_ID=catalog-2", "--COORDINATOR_BASE_URL=" + primaryUrl, "--PEER_BASE_URL=" + primaryUrl);
             var primary = new CatalogFixture(directory.resolve("first.db"), primaryPort,
                     "--COORDINATOR_BASE_URL=" + primaryUrl, "--PEER_BASE_URL=" + proxy.origin(),
                     "--CATALOG_RECOVERY_DELAY_MS=60000")) {
            proxy.on("/internal/catalog/operations/", exchange -> {
                attempts.incrementAndGet();
                if (!available.get()) {
                    ProtocolStub.send(exchange, 503, Map.of("error", "Unavailable fixture peer"));
                    return;
                }
                var reply = secondary.apply(key, key, ProtocolStub.body(exchange).toString());
                ProtocolStub.send(exchange, reply.status(), reply.body());
            });
            assertThat(primary.decrement(2, key).status()).isEqualTo(503);
            for (int tick = 0; tick < 5; tick++) {
                ReflectionTestUtils.invokeMethod(primary.context.getBean(CatalogWrites.class), "recover");
            }
            assertThat(attempts).hasValue(4);
            assertThat(primary.stock(2)).isEqualTo(4);
            assertThat(secondary.stock(2)).isEqualTo(5);
            assertThat(primary.get("/api/catalog/info/2").status()).isEqualTo(503);
            assertThat(primary.db.queryForObject("SELECT phase FROM catalog_writes", String.class)).isEqualTo("APPLIED");
            available.set(true);
            ReflectionTestUtils.invokeMethod(primary.context.getBean(CatalogWrites.class), "recover");
            assertThat(attempts).hasValue(4);
            assertThat(primary.decrement(2, key).status()).isEqualTo(200);
            assertThat(primary.decrement(2, key).status()).isEqualTo(200);
            assertThat(attempts).hasValue(5);
            assertThat(primary.db.queryForObject("SELECT phase FROM catalog_writes", String.class)).isEqualTo("DONE");
            assertThat(secondary.stock(2)).isEqualTo(4);
            assertThat(secondary.db.queryForObject("SELECT COUNT(*) FROM catalog_applies", Integer.class)).isEqualTo(1);
        }
    }

    @Test
    void secondaryDistinguishesUnreachableCoordinatorFromReadStateTimeout() throws Exception {
        int unused = CatalogFixture.availablePort();
        try (var slow = new ProtocolStub()) {
            var release = new CountDownLatch(1);
            slow.on("/internal/catalog/books/2/read-state", exchange -> {
                await(release);
                ProtocolStub.send(exchange, 200, Map.of("version", 0));
            });
            try (var replica = new CatalogFixture(directory.resolve("timeout.db"), 0, "--REPLICA_ID=catalog-2",
                         "--COORDINATOR_BASE_URL=" + slow.origin(), "--PEER_BASE_URL=" + slow.origin(),
                         "--HTTP_INTERNAL_TIMEOUT_MS=200");
                 var disconnected = new CatalogFixture(directory.resolve("disconnected.db"), 0, "--REPLICA_ID=catalog-2",
                         "--COORDINATOR_BASE_URL=" + CatalogFixture.origin(unused),
                         "--PEER_BASE_URL=" + CatalogFixture.origin(unused))) {
                assertThat(replica.get("/api/catalog/info/2").status()).isEqualTo(504);
                assertThat(disconnected.get("/api/catalog/info/2").status()).isEqualTo(503);
                assertThat(disconnected.get("/internal/health/live").status()).isEqualTo(200);
                assertThat(disconnected.get("/internal/health/ready").status()).isEqualTo(503);
                replica.db.execute("ALTER TABLE catalog_versions RENAME TO unavailable_versions");
                assertThat(replica.get("/internal/health/ready").body().path("status").stringValue()).isEqualTo("DOWN");
            } finally {
                release.countDown();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(6, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
