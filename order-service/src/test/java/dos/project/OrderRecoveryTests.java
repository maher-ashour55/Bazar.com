package dos.project;

import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dos.project.OrderReplicationTests.await;
import static org.assertj.core.api.Assertions.assertThat;

class OrderRecoveryTests {
    @TempDir Path directory;

    @Test
    void completedPurchaseAndPeerApplyAreIdempotentWithConflictsRejectedAfterRestart() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            assertThat(fixture.purchase(fixture.coordinatorPort, 2, key).statusCode()).isEqualTo(200);
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(200);
            var conflict = fixture.purchase(fixture.peerPort, 3, key);
            assertThat(conflict.statusCode()).isEqualTo(409);
            assertThat(conflict.body()).contains("KEY_CONFLICT");
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            var row = fixture.logicalRows(false).get(0);
            String payload = "{\"orderId\":\"" + row.get("order_id") + "\",\"bookId\":2,\"title\":\"Book 2\",\"purchasedAt\":\""
                    + row.get("purchased_at") + "\"}";
            fixture.stopPeer();
            fixture.startPeer();
            for (int replay = 0; replay < 2; replay++) {
                var reply = fixture.apply(fixture.peerPort, key, payload);
                assertThat(reply.statusCode()).isEqualTo(200);
                assertThat(reply.body()).contains("APPLIED", key.toString());
            }
            assertThat(fixture.apply(fixture.peerPort, key, payload.replace("Book 2", "Mismatched")).statusCode()).isEqualTo(409);
            assertThat(fixture.apply(fixture.peerPort, UUID.randomUUID(), payload).statusCode()).isEqualTo(409);
            assertThat(fixture.apply(fixture.coordinatorPort, key, payload).statusCode()).isEqualTo(503);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.database(false).queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
        }
    }

    @Test
    void pendingPeerReplicationSurvivesCoordinatorRestartAndResumesFromTheSavedOrder() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            fixture.stopPeer();
            var unavailable = fixture.purchase(fixture.coordinatorPort, 2, key);
            assertPending(unavailable);
            assertThat(fixture.state(key)).isEqualTo("LOCAL_SAVED");
            String saved = fixture.database(true).queryForObject(
                    "SELECT order_id FROM order_operations WHERE operation_id=?", String.class, key.toString());
            fixture.stopCoordinator();
            fixture.startPeer();
            assertThat(health(fixture, fixture.peerPort, "live").statusCode()).isEqualTo(200);
            assertThat(health(fixture, fixture.peerPort, "ready").statusCode()).isEqualTo(503);
            assertThat(fixture.purchase(fixture.peerPort, 2, UUID.randomUUID()).statusCode()).isEqualTo(503);
            fixture.startCoordinator();
            assertThat(health(fixture, fixture.peerPort, "ready").statusCode()).isEqualTo(200);
            assertThat(fixture.state(key)).isEqualTo("SUCCEEDED");
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(200);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.logicalRows(false).get(0).get("order_id")).isEqualTo(saved);
        }
    }

    @Test
    void lostPeerAcknowledgementAndConcurrentReplayNeverDuplicateTheRecord() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            var applied = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            fixture.beforePeerAck = () -> {
                applied.countDown();
                await(release);
            };
            var first = fixture.workers.submit(() -> fixture.purchase(fixture.coordinatorPort, 2, key));
            try {
                await(applied);
                assertThat(fixture.logicalRows(false)).hasSize(1);
                assertPending(fixture.purchase(fixture.peerPort, 2, key));
                var lost = first.get(5, TimeUnit.SECONDS);
                assertThat(lost.statusCode()).isEqualTo(504);
                assertPending(lost);
                assertThat(fixture.state(key)).isEqualTo("LOCAL_SAVED");
            } finally {
                fixture.beforePeerAck = () -> { };
                release.countDown();
            }
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(200);
            assertThat(fixture.applyRequests.get()).isEqualTo(2);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.database(false).queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
        }
    }

    @Test
    void catalogTimeoutAfterExecutionStaysUncertainAcrossRestartWithoutIdempotencyOptIn() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            var release = new CountDownLatch(1);
            fixture.afterDecrement = () -> await(release);
            try {
                var timedOut = fixture.purchase(fixture.coordinatorPort, 2, key);
                assertThat(timedOut.statusCode()).isEqualTo(504);
                assertPending(timedOut);
                assertThat(fixture.state(key)).isEqualTo("DECREMENT_SENT");
                assertThat(fixture.decrements.get()).isEqualTo(1);
            } finally {
                release.countDown();
            }
            fixture.stopCoordinator();
            fixture.startCoordinator();
            assertPending(fixture.purchase(fixture.peerPort, 2, key));
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).isEmpty();
            assertThat(fixture.logicalRows(false)).isEmpty();
        }
    }

    @Test
    void explicitlyIdempotentCatalogCanReplayTheSameDecrementWithoutAnotherStockChange() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.catalogReplayEnabled = true;
            fixture.books.put(2, new AtomicInteger(1));
            fixture.startPeer();
            fixture.startCoordinator();
            UUID key = UUID.randomUUID();
            fixture.dropNextCatalogReply = true;
            assertPending(fixture.purchase(fixture.coordinatorPort, 2, key));
            assertThat(fixture.books.get(2).get()).isZero();
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(200);
            assertThat(fixture.decrementRequests.get()).isEqualTo(2);
            assertThat(fixture.decrements.get()).isEqualTo(1);
            assertThat(fixture.catalogKeys.keySet()).containsExactly(key);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
        }
    }

    @Test
    void localInsertFailurePreservesConfirmedCatalogCheckpointAndResumesWithoutDecrement() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            fixture.database(true).execute("""
                    CREATE TRIGGER simulated_order_failure BEFORE INSERT ON orders
                    BEGIN SELECT RAISE(ABORT, 'test failure'); END
                    """);
            assertPending(fixture.purchase(fixture.coordinatorPort, 2, key));
            assertThat(fixture.state(key)).isEqualTo("CATALOG_CONFIRMED");
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.applyRequests.get()).isZero();
            fixture.database(true).execute("DROP TRIGGER simulated_order_failure");
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(200);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
        }
    }

    @Test
    void localStorageFailureMakesReplicaUnreadyWithoutStoppingLiveness() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            assertThat(fixture.purchase(fixture.coordinatorPort, 2, key).statusCode()).isEqualTo(200);
            var database = fixture.database(true);
            database.execute("ALTER TABLE orders RENAME TO unavailable_orders");
            try {
                assertThat(health(fixture, fixture.coordinatorPort, "live").statusCode()).isEqualTo(200);
                assertThat(health(fixture, fixture.peerPort, "live").statusCode()).isEqualTo(200);
                assertThat(health(fixture, fixture.coordinatorPort, "ready").statusCode()).isEqualTo(503);
                assertThat(health(fixture, fixture.peerPort, "ready").statusCode()).isEqualTo(503);
            } finally {
                database.execute("ALTER TABLE unavailable_orders RENAME TO orders");
            }
            assertThat(health(fixture, fixture.coordinatorPort, "ready").statusCode()).isEqualTo(200);
            assertThat(health(fixture, fixture.peerPort, "ready").statusCode()).isEqualTo(200);
            assertThat(database.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
        }
    }

    @Test
    void precheckOutageIsSafeToRetryAndConfirmedStockRejectionIsTerminal() throws Exception {
        try (var fixture = running()) {
            UUID key = UUID.randomUUID();
            fixture.books.get(2).set(0);
            fixture.catalogUnavailable = true;
            var unavailable = fixture.purchase(fixture.peerPort, 2, key);
            assertThat(unavailable.statusCode()).isEqualTo(503);
            assertThat(unavailable.body()).doesNotContain("WRITE_PENDING");
            assertThat(fixture.state(key)).isEqualTo("RECEIVED");
            fixture.catalogUnavailable = false;
            assertThat(fixture.purchase(fixture.peerPort, 2, key).statusCode()).isEqualTo(409);
            assertThat(fixture.state(key)).isEqualTo("REJECTED");
            fixture.books.get(2).set(5);
            assertThat(fixture.purchase(fixture.coordinatorPort, 2, key).statusCode()).isEqualTo(409);
            assertThat(fixture.logicalRows(true)).isEmpty();
            assertThat(fixture.logicalRows(false)).isEmpty();
            assertThat(fixture.decrementRequests.get()).isZero();
            assertThat(fixture.applyRequests.get()).isZero();
        }
    }

    private OrderReplicaFixture running() throws Exception {
        var fixture = new OrderReplicaFixture(directory);
        try {
            fixture.books.put(2, new AtomicInteger(5));
            fixture.startPeer();
            fixture.startCoordinator();
            return fixture;
        } catch (Exception ex) {
            fixture.close();
            throw ex;
        }
    }

    private static void assertPending(HttpResponse<String> response) {
        assertThat(response.statusCode()).isIn(503, 504);
        assertThat(response.body()).contains("WRITE_PENDING", "operationId");
    }

    private static HttpResponse<String> health(OrderReplicaFixture fixture, int port, String kind) throws Exception {
        return fixture.client.send(HttpRequest.newBuilder(OrderReplicaFixture.origin(port).resolve("/internal/health/" + kind))
                .GET().timeout(Duration.ofSeconds(5)).build(), HttpResponse.BodyHandlers.ofString());
    }
}
