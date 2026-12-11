package dos.catalogserver;

import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dos.catalogserver.CatalogFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

class CatalogRecoveryTests {
    @TempDir Path directory;

    @Test
    void restartAutomaticallyReconcilesAnInterruptedWriteAfterThePeerReturns() throws Exception {
        UUID key = UUID.randomUUID();
        UUID epoch = UUID.randomUUID();
        int peerPort = availablePort();
        var recovered = new CountDownLatch(1);
        var observed = new AtomicReference<String>();
        try (var frontend = new ProtocolStub()) {
            frontend.on("/internal/cache/invalidate/2",
                    exchange -> ProtocolStub.cacheAck(exchange, ProtocolStub.body(exchange), "FENCED"));
            frontend.on("/internal/cache/complete/2", exchange -> {
                var notice = ProtocolStub.body(exchange);
                observed.set(notice.path("outcome").stringValue() + ":" + notice.path("version").longValue());
                ProtocolStub.cacheAck(exchange, notice, "RELEASED");
                recovered.countDown();
            });
            Path primaryDb = directory.resolve("primary.db");
            int port = availablePort();
            while (port == peerPort) {
                port = availablePort();
            }
            var coordinator = "--COORDINATOR_BASE_URL=" + origin(port);
            var peer = "--PEER_BASE_URL=" + origin(peerPort);
            var cache = "--FRONTEND_BASE_URL=" + frontend.origin();
            try (var primary = new CatalogFixture(primaryDb, port, coordinator, peer, cache,
                    "--CATALOG_RECOVERY_DELAY_MS=60000")) {
                assertThat(primary.register(null, epoch).status()).isEqualTo(200);
                var reply = primary.decrement(2, key);
                assertThat(reply.status()).isEqualTo(503);
                assertThat(reply.body().path("code").stringValue()).isEqualTo("WRITE_PENDING");
                assertThat(primary.stock(2)).isEqualTo(4);
                assertThat(phase(primary, key)).isEqualTo("APPLIED");
                assertThat(primary.update(2, UUID.randomUUID(), "{\"quantity\":10}").status()).isEqualTo(503);
                assertThat(primary.get("/api/catalog/info/2").status()).isEqualTo(503);
                assertThat(recovered.getCount()).isEqualTo(1);
            }

            try (var secondary = new CatalogFixture(directory.resolve("secondary.db"), peerPort, coordinator,
                    "--REPLICA_ID=catalog-2", "--PEER_BASE_URL=" + origin(port));
                 var restarted = new CatalogFixture(primaryDb, port, coordinator, peer, cache,
                         "--CATALOG_RECOVERY_DELAY_MS=150")) {
                assertThat(recovered.await(6, TimeUnit.SECONDS)).isTrue();
                Instant deadline = Instant.now().plus(Duration.ofSeconds(3));
                while (!"DONE".equals(phase(restarted, key)) && Instant.now().isBefore(deadline)) {
                    Thread.sleep(20);
                }
                assertThat(phase(restarted, key)).isEqualTo("DONE");
                assertThat(observed.get()).isEqualTo("COMMITTED:1");
                assertThat(restarted.get("/internal/catalog/cache-session").body().path("epoch").stringValue())
                        .isEqualTo(epoch.toString());
                assertThat(restarted.decrement(2, key).status()).isEqualTo(200);
                assertThat(restarted.stock(2)).isEqualTo(4);
                assertThat(secondary.stock(2)).isEqualTo(4);
                assertThat(secondary.get("/api/catalog/info/2").status()).isEqualTo(200);
            }
        }
    }

    @Test
    void restartKeepsSynchronizedWriteFencedUntilCompletionInTheNewEpoch() throws Exception {
        UUID initial = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        var acceptedEpoch = new AtomicReference<>(initial);
        var observedCompletion = new AtomicReference<String>();
        Path file = directory.resolve("completion.db");
        try (var frontend = new ProtocolStub()) {
            frontend.on("/internal/cache/invalidate/2",
                    exchange -> ProtocolStub.cacheAck(exchange, ProtocolStub.body(exchange), "FENCED"));
            frontend.on("/internal/cache/complete/2", exchange -> {
                var body = ProtocolStub.body(exchange);
                String epoch = body.path("epoch").stringValue();
                if (initial.toString().equals(epoch) || !acceptedEpoch.get().toString().equals(epoch)) {
                    ProtocolStub.send(exchange, 503, Map.of("error", "completion acknowledgement missing"));
                    return;
                }
                observedCompletion.set(epoch);
                ProtocolStub.cacheAck(exchange, body, "RELEASED");
            });
            var cache = "--FRONTEND_BASE_URL=" + frontend.origin();
            try (var primary = new CatalogFixture(file, 0, cache, "--CATALOG_RECOVERY_DELAY_MS=60000")) {
                assertThat(primary.register(null, initial).status()).isEqualTo(200);
                assertThat(primary.decrement(2, key).status()).isEqualTo(503);
                assertThat(phase(primary, key)).isEqualTo("REPLICATED");
                assertThat(primary.stock(2)).isEqualTo(4);
            }
            try (var restarted = new CatalogFixture(file, 0, cache, "--CATALOG_RECOVERY_DELAY_MS=60000")) {
                var fence = restarted.register(initial, next).body().path("pending").get(0);
                assertThat(fence.path("operationId").stringValue()).isEqualTo(key.toString());
                assertThat(fence.path("baseVersion").longValue()).isZero();
                assertThat(restarted.get("/api/catalog/info/2").status()).isEqualTo(503);
                acceptedEpoch.set(next);
                assertThat(restarted.decrement(2, key).status()).isEqualTo(200);
                assertThat(observedCompletion.get()).isEqualTo(next.toString());
                assertThat(restarted.stock(2)).isEqualTo(4);
                assertThat(restarted.register(initial, next).body().path("pending").isEmpty()).isTrue();
            }
        }
    }

    @Test
    void newEpochDropsAnUnacknowledgedIntentLostBeforeAnyDatabaseMutation() throws Exception {
        UUID initial = UUID.randomUUID();
        UUID next = UUID.randomUUID();
        UUID key = UUID.randomUUID();
        var file = directory.resolve("transient.db");
        try (var frontend = new ProtocolStub()) {
            frontend.on("/internal/cache/invalidate/2", exchange -> {
                ProtocolStub.body(exchange);
                ProtocolStub.send(exchange, 503, Map.of("error", "no invalidation acknowledgement"));
            });
            var cache = "--FRONTEND_BASE_URL=" + frontend.origin();
            try (var primary = new CatalogFixture(file, 0, cache, "--CATALOG_RECOVERY_DELAY_MS=60000")) {
                assertThat(primary.register(null, initial).status()).isEqualTo(200);
                assertThat(primary.decrement(2, key).status()).isEqualTo(503);
                assertThat(primary.register(null, initial).body().path("pending").size()).isEqualTo(1);
                assertThat(primary.stock(2)).isEqualTo(5);
            }
            try (var restarted = new CatalogFixture(file, 0, cache, "--CATALOG_RECOVERY_DELAY_MS=60000")) {
                var registration = restarted.register(initial, next);
                assertThat(registration.status()).isEqualTo(200);
                assertThat(registration.body().path("pending").isEmpty()).isTrue();
                assertThat(restarted.stock(2)).isEqualTo(5);
            }
        }
    }

    @Test
    void abortedDecrementRemainsRejectedEvenAfterStockIsReplenished() throws Exception {
        UUID empty = UUID.randomUUID();
        var result = new AtomicReference<String>();
        try (var frontend = new ProtocolStub();
             var primary = new CatalogFixture(directory.resolve("aborted.db"), 0,
                     "--FRONTEND_BASE_URL=" + frontend.origin(), "--CATALOG_RECOVERY_DELAY_MS=60000")) {
            frontend.on("/internal/cache/invalidate/2",
                    exchange -> ProtocolStub.cacheAck(exchange, ProtocolStub.body(exchange), "FENCED"));
            frontend.on("/internal/cache/complete/2", exchange -> {
                var notice = ProtocolStub.body(exchange);
                if (empty.toString().equals(notice.path("operationId").stringValue())) {
                    result.set(notice.path("outcome").stringValue() + ":" + notice.path("version").longValue());
                }
                ProtocolStub.cacheAck(exchange, notice, "RELEASED");
            });
            assertThat(primary.register(null, UUID.randomUUID()).status()).isEqualTo(200);
            assertThat(primary.update(2, UUID.randomUUID(), "{\"quantity\":0}").status()).isEqualTo(200);
            assertThat(primary.decrement(2, empty).body().path("code").stringValue()).isEqualTo("OUT_OF_STOCK");
            assertThat(result.get()).isEqualTo("ABORTED:1");
            assertThat(primary.update(2, UUID.randomUUID(), "{\"quantity\":7}").status()).isEqualTo(200);
            assertThat(primary.decrement(2, empty).status()).isEqualTo(409);
            assertThat(primary.stock(2)).isEqualTo(7);
        }
    }

    private static String phase(CatalogFixture catalog, UUID key) {
        return catalog.db.queryForObject("SELECT phase FROM catalog_writes WHERE operation_id=?", String.class,
                key.toString());
    }
}
