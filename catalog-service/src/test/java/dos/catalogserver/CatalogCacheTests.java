package dos.catalogserver;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogCacheTests {
    @TempDir Path directory;

    @Test
    void replaysPeerSnapshotWithoutReapplyingWhenTheAcknowledgementDisappears() throws Exception {
        var peerCalls = new AtomicInteger();
        var releases = new AtomicInteger();
        UUID key = UUID.randomUUID();
        int port = CatalogFixture.availablePort();
        String coordinator = "--COORDINATOR_BASE_URL=" + CatalogFixture.origin(port);
        try (var frontend = new ProtocolStub(); var proxy = new ProtocolStub();
             var primary = new CatalogFixture(directory.resolve("primary.db"), port, coordinator,
                     "--FRONTEND_BASE_URL=" + frontend.origin(), "--PEER_BASE_URL=" + proxy.origin(),
                     "--CATALOG_RECOVERY_DELAY_MS=60000");
             var secondary = new CatalogFixture(directory.resolve("secondary.db"), 0, coordinator,
                     "--REPLICA_ID=catalog-2", "--PEER_BASE_URL=" + CatalogFixture.origin(port))) {
            frontend.on("/internal/cache/invalidate/2",
                    exchange -> ProtocolStub.cacheAck(exchange, ProtocolStub.body(exchange), "FENCED"));
            frontend.on("/internal/cache/complete/2", exchange -> {
                releases.incrementAndGet();
                ProtocolStub.cacheAck(exchange, ProtocolStub.body(exchange), "RELEASED");
            });
            proxy.on("/internal/catalog/operations/" + key, exchange -> {
                var applied = secondary.http.put().uri(exchange.getRequestURI().getPath())
                        .header("Content-Type", "application/json").header("Idempotency-Key", key.toString())
                        .header("X-Internal-Service-Token", exchange.getRequestHeaders().getFirst("X-Internal-Service-Token"))
                        .body(ProtocolStub.body(exchange)).exchange(CatalogFixture::reply);
                if (peerCalls.incrementAndGet() == 1 && applied.status() == 200) {
                    // Apply succeeded, but the return path can no longer deliver its ACK.
                    ProtocolStub.send(exchange, 502, Map.of("error", "upstream acknowledgement lost"));
                    return;
                }
                ProtocolStub.send(exchange, applied.status(), applied.body());
            });

            assertThat(primary.register(null, UUID.randomUUID()).status()).isEqualTo(200);
            var pending = primary.decrement(2, key);
            assertThat(pending.status()).isEqualTo(503);
            assertThat(pending.body().path("operationId").stringValue()).isEqualTo(key.toString());
            assertThat(primary.stock(2)).isEqualTo(4);
            assertThat(secondary.stock(2)).isEqualTo(4);
            assertThat(primary.get("/api/catalog/info/2").status()).isEqualTo(503);
            assertThat(secondary.get("/api/catalog/info/2").status()).isEqualTo(503);
            assertThat(releases).hasValue(0);

            assertThat(primary.decrement(2, key).status()).isEqualTo(200);
            assertThat(peerCalls).hasValue(2);
            assertThat(releases).hasValue(1);
            assertThat(secondary.db.queryForObject("SELECT COUNT(*) FROM catalog_applies", Integer.class)).isEqualTo(1);
            assertThat(primary.stock(2)).isEqualTo(4);
            assertThat(secondary.stock(2)).isEqualTo(4);
        }
    }

    @Test
    void blocksMutationUntilFrontendAcknowledgesAndReleasesOnlyAfterCommit() throws Exception {
        var available = new AtomicBoolean();
        var events = new CopyOnWriteArrayList<String>();
        UUID key = UUID.randomUUID();
        UUID epoch = UUID.randomUUID();
        try (var frontend = new ProtocolStub();
             var primary = new CatalogFixture(directory.resolve("primary.db"), 0,
                     "--FRONTEND_BASE_URL=" + frontend.origin(), "--CATALOG_RECOVERY_DELAY_MS=60000")) {
            frontend.on("/internal/cache/invalidate/2", exchange -> {
                var notice = ProtocolStub.body(exchange);
                events.add("invalidate:" + primary.stock(2) + ":" + notice.path("baseVersion").longValue());
                if (!available.get()) {
                    ProtocolStub.send(exchange, 503, Map.of("error", "unavailable"));
                    return;
                }
                ProtocolStub.cacheAck(exchange, notice, "FENCED");
            });
            frontend.on("/internal/cache/complete/2", exchange -> {
                var notice = ProtocolStub.body(exchange);
                events.add("complete:" + primary.stock(2) + ":" + notice.path("outcome").stringValue());
                ProtocolStub.cacheAck(exchange, notice, "RELEASED");
            });

            var path = "/internal/catalog/cache-session";
            assertThat(primary.get(path).body().path("epoch").isNull()).isTrue();
            assertThat(primary.register(null, epoch).status()).isEqualTo(200);
            assertThat(primary.register(null, UUID.randomUUID()).status()).isEqualTo(409);
            assertThat(primary.decrement(2, key).status()).isEqualTo(503);
            assertThat(primary.stock(2)).isEqualTo(5);
            assertThat(primary.db.queryForObject("SELECT COUNT(*) FROM catalog_writes", Integer.class)).isZero();
            assertThat(primary.register(null, epoch).body().path("pending").get(0).path("operationId").stringValue())
                    .isEqualTo(key.toString());
            assertThat(primary.update(2, key, "{\"quantity\":9}").status()).isEqualTo(409);

            available.set(true);
            assertThat(primary.decrement(2, key).status()).isEqualTo(200);
            assertThat(primary.decrement(2, key).body().path("quantity").intValue()).isEqualTo(4);
            assertThat(events).containsExactly("invalidate:5:0", "invalidate:5:0", "complete:4:COMMITTED");
            assertThat(primary.register(null, epoch).body().path("pending").isEmpty()).isTrue();
        }
    }
}
