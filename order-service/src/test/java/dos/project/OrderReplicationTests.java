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

import static org.assertj.core.api.Assertions.assertThat;

class OrderReplicationTests {
    @TempDir Path directory;

    @Test
    void bothIngressesUseOneCoordinatorAndWaitForDurablePeerApply() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.books.put(2, new AtomicInteger(4));
            fixture.startPeer();
            fixture.startCoordinator();
            UUID direct = UUID.randomUUID();
            UUID forwarded = UUID.randomUUID();
            assertThat(fixture.purchase(fixture.coordinatorPort, 2, direct).statusCode()).isEqualTo(200);
            var acknowledgedAfterApply = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            fixture.beforePeerAck = () -> {
                acknowledgedAfterApply.countDown();
                await(release);
            };
            var purchase = fixture.workers.submit(() -> fixture.purchase(fixture.peerPort, 2, forwarded));
            try {
                assertThat(acknowledgedAfterApply.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(purchase.isDone()).isFalse();
                assertThat(fixture.logicalRows(false)).hasSize(2);
                assertThat(fixture.state(forwarded)).isEqualTo("LOCAL_SAVED");
            } finally {
                release.countDown();
            }
            var response = purchase.get(5, TimeUnit.SECONDS);
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Idempotency-Key")).contains(forwarded.toString());
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
            assertThat(response.body()).contains("bought book Book 2");
            assertThat(fixture.logicalRows(true)).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.decrementRequests.get()).isEqualTo(2);
            assertThat(fixture.catalogKeys.keySet()).containsExactlyInAnyOrder(direct, forwarded);
            assertThat(fixture.applyRequests.get()).isEqualTo(2);
            assertThat(fixture.apply(fixture.peerPort, UUID.randomUUID(), "{}").statusCode()).isEqualTo(400);
        }
    }

    @Test
    void peerRejectsMalformedRecordsAndPathHeaderMismatchBeforePersistence() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.startPeer();
            UUID operation = UUID.randomUUID();
            String payload = """
                    {"orderId":"%s","bookId":2,"title":"Book 2","purchasedAt":"2026-12-11T00:00:00Z"}
                    """.formatted(UUID.randomUUID());
            var mismatch = HttpRequest.newBuilder(OrderReplicaFixture.origin(fixture.peerPort)
                            .resolve("/internal/order/operations/" + operation))
                    .timeout(Duration.ofSeconds(4))
                    .header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("X-Internal-Service-Token", fixture.token)
                    .header("Content-Type", "application/json")
                    .PUT(HttpRequest.BodyPublishers.ofString(payload)).build();
            var response = fixture.client.send(mismatch, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(400);
            assertThat(response.headers().firstValue("Content-Type").orElseThrow()).startsWith("application/json");
            assertThat(fixture.apply(fixture.peerPort, operation,
                    payload.replace("\"bookId\":2", "\"bookId\":0")).statusCode()).isEqualTo(400);
            assertThat(fixture.apply(fixture.peerPort, operation,
                    payload.replace("2026-12-11T00:00:00Z", "invalid")).statusCode()).isEqualTo(400);
            assertThat(fixture.logicalRows(false)).isEmpty();
            assertThat(fixture.database(false).queryForObject("SELECT COUNT(*) FROM order_operations",
                    Integer.class)).isZero();
            assertThat(fixture.database(false).queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
        }
    }

    @Test
    void unavailableReplicaOrCoordinatorNeverProducesSuccess() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.books.put(2, new AtomicInteger(4));
            fixture.startCoordinator();
            UUID key = UUID.randomUUID();
            assertThat(fixture.purchase(fixture.coordinatorPort, 2, key).statusCode()).isEqualTo(503);
            assertThat(fixture.state(key)).isEqualTo("LOCAL_SAVED");
            fixture.stopCoordinator();
            fixture.startPeer();
            assertThat(fixture.purchase(fixture.peerPort, 2, UUID.randomUUID()).statusCode()).isEqualTo(503);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
        }
    }

    static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, TimeUnit.SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }
}
