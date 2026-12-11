package dos.catalogserver;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dos.catalogserver.CatalogFixture.*;
import static org.assertj.core.api.Assertions.assertThat;

class CatalogReplicationTests {
    @TempDir Path directory;

    @Test
    void responseWaitsForPeerAcknowledgement() throws Exception {
        UUID key = UUID.randomUUID();
        var received = new CountDownLatch(1);
        var acknowledge = new CountDownLatch(1);
        var mock = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        mock.createContext("/internal/catalog/operations/" + key, exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                received.countDown();
                if (!acknowledge.await(5, TimeUnit.SECONDS)) {
                    exchange.sendResponseHeaders(503, -1);
                    return;
                }
                byte[] payload = ("{\"operationId\":\"" + key + "\",\"state\":\"APPLIED\"}")
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, payload.length);
                exchange.getResponseBody().write(payload);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        mock.start();
        int port = availablePort();
        var pool = Executors.newSingleThreadExecutor();
        try (var primary = new CatalogFixture(directory.resolve("primary.db"), port,
                "--COORDINATOR_BASE_URL=" + origin(port), "--PEER_BASE_URL=" + origin(mock.getAddress().getPort()),
                "--HTTP_INTERNAL_TIMEOUT_MS=8000")) {
            var purchase = pool.submit(() -> primary.decrement(2, key));
            try {
                assertThat(received.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(primary.stock(2)).isEqualTo(4);
                assertThat(primary.get("/api/catalog/info/2").status()).isEqualTo(503);
                assertThat(purchase.isDone()).isFalse();
            } finally {
                acknowledge.countDown();
            }
            assertThat(purchase.get(5, TimeUnit.SECONDS).status()).isEqualTo(200);
        } finally {
            pool.shutdownNow();
            mock.stop(0);
        }
    }

    @Test
    void twoInstancesApplyEveryMutationAndSerializeLastCopyContention() throws Exception {
        var primaryDb = directory.resolve("primary.db");
        var secondaryDb = directory.resolve("secondary.db");
        int port = availablePort();
        int peerPort = availablePort();
        while (peerPort == port) {
            peerPort = availablePort();
        }
        String coordinator = "--COORDINATOR_BASE_URL=" + origin(port);
        try (var primary = new CatalogFixture(primaryDb, port, coordinator, "--PEER_BASE_URL=" + origin(peerPort));
             var secondary = new CatalogFixture(secondaryDb, peerPort, coordinator,
                     "--REPLICA_ID=catalog-2", "--PEER_BASE_URL=" + origin(port))) {
            assertThat(Files.isSameFile(primaryDb, secondaryDb)).isFalse();
            assertThat(primary.db.queryForList("SELECT * FROM books ORDER BY id"))
                    .hasSize(7).isEqualTo(secondary.db.queryForList("SELECT * FROM books ORDER BY id"));

            assertThat(primary.update(2, UUID.randomUUID(), "{\"price\":42.5}").status()).isEqualTo(200);
            assertThat(secondary.update(2, UUID.randomUUID(), "{\"quantity\":3}").status()).isEqualTo(200);
            assertThat(primary.update(2, UUID.randomUUID(), "{\"quantity\":2,\"price\":36.5}").status()).isEqualTo(200);

            UUID purchase = UUID.randomUUID();
            assertThat(secondary.decrement(2, purchase).status()).isEqualTo(200);
            assertThat(primary.decrement(2, purchase).body().path("quantity").intValue()).isEqualTo(1);
            assertThat(primary.update(2, purchase, "{\"quantity\":10}").status()).isEqualTo(409);
            assertThat(primary.stock(2)).isEqualTo(1);
            assertThat(secondary.stock(2)).isEqualTo(1);

            UUID primaryKey = UUID.randomUUID();
            UUID secondaryKey = UUID.randomUUID();
            var start = new CyclicBarrier(2);
            var pool = Executors.newFixedThreadPool(2);
            try {
                var first = pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return primary.decrement(2, primaryKey).status();
                });
                var second = pool.submit(() -> {
                    start.await(5, TimeUnit.SECONDS);
                    return secondary.decrement(2, secondaryKey).status();
                });
                assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                        .containsExactlyInAnyOrder(200, 409);
            } finally {
                pool.shutdownNow();
            }
            assertThat(primary.stock(2)).isZero();
            assertThat(secondary.stock(2)).isZero();
            var previous = "{\"bookId\":2,\"baseVersion\":3,\"version\":4,\"price\":36.5,\"quantity\":1}";
            assertThat(secondary.apply(purchase, purchase, previous).status()).isEqualTo(200);
            assertThat(secondary.stock(2)).isZero();
            UUID unrecognized = UUID.randomUUID();
            assertThat(secondary.apply(unrecognized, purchase, previous).status()).isEqualTo(400);
            assertThat(secondary.apply(unrecognized, unrecognized, previous).body().path("code").stringValue())
                    .isEqualTo("VERSION_CONFLICT");
            assertThat(secondary.apply(purchase, purchase, previous.replace("36.5", "5")).status()).isEqualTo(409);
            assertThat(secondary.apply(purchase, purchase, previous.replace("\"quantity\":1", "\"quantity\":1.5"))
                    .status()).isEqualTo(400);
            assertThat(secondary.get("/api/catalog/info/2").body().path("price").doubleValue()).isEqualTo(36.5);
            assertThat(primary.db.queryForList("SELECT * FROM books ORDER BY id"))
                    .isEqualTo(secondary.db.queryForList("SELECT * FROM books ORDER BY id"));
            assertThat(secondary.db.queryForObject("SELECT COUNT(*) FROM catalog_applies", Integer.class)).isEqualTo(5);
        }
    }
}
