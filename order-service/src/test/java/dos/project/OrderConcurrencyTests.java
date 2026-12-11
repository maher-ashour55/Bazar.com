package dos.project;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static dos.project.OrderReplicationTests.await;
import static org.assertj.core.api.Assertions.assertThat;

class OrderConcurrencyTests {
    @TempDir Path directory;

    @Test
    void twoDistinctPurchasesRaceForTheLastCopyThroughDifferentIngresses() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.books.put(2, new AtomicInteger(1));
            fixture.startPeer();
            fixture.startCoordinator();
            var bothLookedUp = new CountDownLatch(2);
            fixture.beforeCatalogLookup = () -> {
                bothLookedUp.countDown();
                await(bothLookedUp);
            };
            var first = fixture.workers.submit(() -> fixture.purchase(fixture.coordinatorPort, 2, UUID.randomUUID()));
            var second = fixture.workers.submit(() -> fixture.purchase(fixture.peerPort, 2, UUID.randomUUID()));
            assertThat(List.of(first.get(8, TimeUnit.SECONDS).statusCode(), second.get(8, TimeUnit.SECONDS).statusCode()))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(fixture.books.get(2).get()).isZero();
            assertThat(fixture.decrementRequests.get()).isEqualTo(2);
            assertThat(fixture.decrements.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
        }
    }

    @Test
    void concurrentDuplicatesReturnPendingAndDoNotExecuteAnotherDecrement() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.books.put(2, new AtomicInteger(3));
            fixture.startPeer();
            fixture.startCoordinator();
            UUID key = UUID.randomUUID();
            var arrived = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            fixture.beforeCatalogLookup = () -> {
                arrived.countDown();
                await(release);
            };
            var primary = fixture.workers.submit(() -> fixture.purchase(fixture.coordinatorPort, 2, key));
            try {
                await(arrived);
                var duplicate = fixture.purchase(fixture.peerPort, 2, key);
                assertThat(duplicate.statusCode()).isEqualTo(503);
                assertThat(duplicate.body()).contains("WRITE_PENDING");
                assertThat(fixture.purchase(fixture.peerPort, 3, key).statusCode()).isEqualTo(409);
                assertThat(fixture.decrementRequests.get()).isZero();
            } finally {
                release.countDown();
            }
            assertThat(primary.get(8, TimeUnit.SECONDS).statusCode()).isEqualTo(200);
            assertThat(fixture.decrementRequests.get()).isEqualTo(1);
            assertThat(fixture.logicalRows(true)).hasSize(1).isEqualTo(fixture.logicalRows(false));
        }
    }

    @Test
    void concurrentDistinctBooksPersistMatchingImmutableRecords() throws Exception {
        try (var fixture = new OrderReplicaFixture(directory)) {
            fixture.books.put(2, new AtomicInteger(24));
            fixture.books.put(3, new AtomicInteger(24));
            fixture.startPeer();
            fixture.startCoordinator();
            var starts = new CountDownLatch(1);
            List<Future<HttpResponse<String>>> tasks = new ArrayList<>();
            for (int n = 0; n < 24; n++) {
                int port = n % 2 == 0 ? fixture.coordinatorPort : fixture.peerPort;
                int bookId = n % 3 == 0 ? 2 : 3;
                tasks.add(fixture.workers.submit(() -> {
                    await(starts);
                    return fixture.purchase(port, bookId, UUID.randomUUID());
                }));
            }
            starts.countDown();
            for (var task : tasks) {
                var response = task.get(10, TimeUnit.SECONDS);
                assertThat(response.statusCode()).as("Concurrent purchase response: %s", response.body()).isEqualTo(200);
            }
            assertThat(fixture.decrementRequests.get()).isEqualTo(24);
            assertThat(fixture.decrements.get()).isEqualTo(24);
            assertThat(fixture.applyRequests.get()).isEqualTo(24);
            assertThat(fixture.logicalRows(true)).hasSize(24).isEqualTo(fixture.logicalRows(false));
            assertThat(fixture.logicalRows(true).stream().map(row -> row.get("order_id"))).doesNotHaveDuplicates();
            System.out.println("Order concurrent workload: requests=24 confirmed=24 equivalentRecords=24 duplicates=0");
        }
    }
}
