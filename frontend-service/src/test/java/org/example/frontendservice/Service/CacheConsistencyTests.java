package org.example.frontendservice.Service;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.example.frontendservice.Controller.CacheNotificationController;
import org.example.frontendservice.Controller.FrontendController;
import org.example.frontendservice.config.AppConfig;
import org.example.frontendservice.config.BackendReplicas;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CacheConsistencyTests {
    private final org.example.frontendservice.config.InternalServiceAuth authentication =
            new org.example.frontendservice.config.InternalServiceAuth(UUID.randomUUID().toString(), true);
    private final UUID epoch = UUID.randomUUID();
    private final AtomicInteger stock = new AtomicInteger(10);
    private final AtomicInteger reads = new AtomicInteger();
    private final BookInfoCache cache = new BookInfoCache(new JsonMapper(), 2);
    private final CacheWriteCoordinator coordinator = new CacheWriteCoordinator(cache, true);
    private HttpServer catalog;
    private java.util.concurrent.ExecutorService catalogWorkers;
    private URI origin;
    private MockMvc mvc;
    private volatile Runnable hold = () -> { };

    @BeforeEach
    void startCatalog() throws IOException {
        catalog = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        catalog.createContext("/api/catalog/info/", request -> {
            reads.incrementAndGet();
            int quantity = stock.get();
            if (request.getRequestURI().getPath().endsWith("/1")) {
                hold.run();
            }
            send(request, 200, "{\"title\":\"Book\",\"quantity\":" + quantity + ",\"price\":5}");
        });
        catalog.createContext("/api/catalog/search/", request -> send(request, 200,
                "[{\"id\":1,\"title\":\"Book\"}]"));
        catalogWorkers = Executors.newFixedThreadPool(4);
        catalog.setExecutor(catalogWorkers);
        catalog.start();
        origin = URI.create("http://127.0.0.1:" + catalog.getAddress().getPort());
        coordinator.install(epoch, List.of());
        mvc = frontend(true);
    }

    @AfterEach
    void stopCatalog() {
        if (catalog != null) {
            catalog.stop(0);
            catalogWorkers.shutdownNow();
        }
    }

    @Test
    void invalidationEvictsBeforeAckAndPendingBookDoesNotReachBackend() throws Exception {
        info(1, 10);
        UUID op = UUID.randomUUID();
        invalidate(1, op, epoch, 7, 200);
        assertThat(cache.get(1)).isNull();
        unavailable(1);
        assertThat(reads.get()).isEqualTo(1);
        info(2, 10);
        stock.set(9);
        complete(1, op, epoch, "COMMITTED", 8, 200);
        info(1, 9);
        info(1, 9);
        assertThat(reads.get()).isEqualTo(3);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void delayedCatalogResponseIsRejectedEvenAfterCompletion(boolean cacheEnabled) throws Exception {
        mvc = frontend(cacheEnabled);
        var arrived = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        hold = () -> {
            arrived.countDown();
            await(release);
        };
        try {
            var response = worker.submit(() -> mvc.perform(get("/info/1")).andReturn().getResponse());
            await(arrived);
            UUID op = UUID.randomUUID();
            invalidate(1, op, epoch, 7, 200);
            unavailable(1);
            stock.set(9);
            complete(1, op, epoch, "COMMITTED", 8, 200);
            release.countDown();

            assertThat(response.get(5, SECONDS).getStatus()).isEqualTo(503);
            assertThat(cache.get(1)).isNull();
            info(1, 9);
            info(1, 9);
            assertThat(reads.get()).isEqualTo(cacheEnabled ? 2 : 3);
            assertThat(cache.metricsSnapshot().staleResponses()).isEqualTo(1);
            assertThat(cache.metricsSnapshot().coordinationRejections()).isEqualTo(1);
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void aPreviouslySelectedHitKeepsItsSnapshotWhileLaterReadsAreFenced() throws Exception {
        info(1, 10);
        var selected = new CountDownLatch(1);
        var deliver = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var response = worker.submit(() -> {
                var hit = coordinator.beginRead(1, true).hit();
                selected.countDown();
                await(deliver);
                return hit;
            });
            await(selected);
            UUID operation = UUID.randomUUID();
            invalidate(1, operation, epoch, 7, 200);
            unavailable(1);
            mvc.perform(get("/search/{topic}", "systems")).andExpect(status().isOk())
                    .andExpect(jsonPath("$[0].id").value(1));
            assertThat(reads.get()).isEqualTo(1);
            assertThat(cache.get(1)).isNull();
            stock.set(9);
            complete(1, operation, epoch, "COMMITTED", 8, 200);
            info(1, 9);
            deliver.countDown();
            var old = response.get(5, SECONDS);
            assertThat(old.getStatusCode().value()).isEqualTo(200);
            assertThat(new JsonMapper().readTree((byte[]) old.getBody()).path("quantity").intValue()).isEqualTo(10);
            info(1, 9);
            assertThat(reads.get()).isEqualTo(2);
        } finally {
            deliver.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void twoOldMissesReleasedInReverseOrderCannotRepopulateAcrossTwoWrites() throws Exception {
        var firstArrived = new CountDownLatch(1);
        var secondArrived = new CountDownLatch(1);
        var releaseFirst = new CountDownLatch(1);
        var releaseSecond = new CountDownLatch(1);
        var order = new AtomicInteger();
        var workers = Executors.newFixedThreadPool(2);
        hold = () -> {
            if (order.getAndIncrement() == 0) {
                firstArrived.countDown();
                await(releaseFirst);
            } else {
                secondArrived.countDown();
                await(releaseSecond);
            }
        };
        try {
            var first = workers.submit(() -> mvc.perform(get("/info/1")).andReturn().getResponse());
            await(firstArrived);
            var second = workers.submit(() -> mvc.perform(get("/info/1")).andReturn().getResponse());
            await(secondArrived);
            UUID older = UUID.randomUUID();
            invalidate(1, older, epoch, 7, 200);
            stock.set(9);
            complete(1, older, epoch, "COMMITTED", 8, 200);
            UUID newer = UUID.randomUUID();
            invalidate(1, newer, epoch, 8, 200);
            complete(1, older, epoch, "COMMITTED", 8, 200);
            unavailable(1);
            info(2, 9);
            info(3, 9);
            info(4, 9);
            assertThat(cache.metricsSnapshot().evictions()).isEqualTo(1);
            unavailable(1);
            stock.set(8);
            complete(1, newer, epoch, "COMMITTED", 9, 200);
            releaseSecond.countDown();
            assertThat(second.get(5, SECONDS).getStatus()).isEqualTo(503);
            assertThat(cache.get(1)).isNull();
            releaseFirst.countDown();
            assertThat(first.get(5, SECONDS).getStatus()).isEqualTo(503);
            assertThat(cache.get(1)).isNull();
            assertThat(cache.metricsSnapshot().staleResponses()).isEqualTo(2);
            info(1, 8);
            info(1, 8);
            assertThat(reads.get()).isEqualTo(6);
        } finally {
            releaseFirst.countDown();
            releaseSecond.countDown();
            workers.shutdownNow();
        }
    }

    @Test
    void overlappingUnknownDuplicateAndDelayedMessagesOnlyReleaseTheirOwnFence() throws Exception {
        UUID older = UUID.randomUUID();
        UUID newer = UUID.randomUUID();
        invalidate(1, older, epoch, 7, 200);
        invalidate(1, older, epoch, 7, 200);
        invalidate(1, older, epoch, 8, 409);
        invalidate(2, older, epoch, 7, 409);
        invalidate(1, newer, epoch, 8, 200);
        complete(1, UUID.randomUUID(), epoch, "COMMITTED", 8, 409);
        complete(2, newer, epoch, "ABORTED", 8, 409);
        complete(1, older, epoch, "COMMITTED", 8, 200);
        complete(1, older, epoch, "COMMITTED", 8, 200);
        invalidate(1, older, epoch, 7, 200);
        unavailable(1);
        info(2, 10);
        complete(1, newer, epoch, "ABORTED", 8, 200);
        stock.set(9);
        info(1, 9);
        invalidate(1, UUID.randomUUID(), epoch, 7, 409);
        assertThat(cache.metricsSnapshot().invalidations()).isEqualTo(2);
        assertThat(cache.metricsSnapshot().duplicateInvalidations()).isEqualTo(2);
    }

    @Test
    void lostCompletionAndUncertainWriteRemainFencedWithStorageDisabled() throws Exception {
        mvc = frontend(false);
        UUID op = UUID.randomUUID();
        invalidate(1, op, epoch, 7, 200);
        complete(1, op, epoch, "PENDING", 8, 400);
        complete(1, op, epoch, "ABORTED", 8, 409);
        for (int i = 0; i < 5; i++) {
            unavailable(1);
        }
        assertThat(reads.get()).isZero();
        info(2, 10);
        assertThat(cache.get(2)).isNull();
        complete(1, op, epoch, "ABORTED", 7, 200);
        info(1, 10);
    }

    @Test
    void aNewEpochBlocksReadsUntilThePendingSnapshotIsInstalled() throws Exception {
        UUID op = UUID.randomUUID();
        invalidate(1, op, epoch, 7, 200);
        assertThat(coordinator.bootstrapNeeded(0)).isTrue();
        unavailable(1);
        unavailable(2);
        mvc.perform(get("/internal/health/ready")).andExpect(status().isServiceUnavailable());
        complete(1, op, epoch, "COMMITTED", 8, 503);
        UUID restarted = UUID.randomUUID();
        coordinator.install(restarted, List.of(new CacheWriteCoordinator.Fence(1, op, 7)));
        mvc.perform(get("/internal/health/ready")).andExpect(status().isOk());
        unavailable(1);
        info(2, 10);
        complete(1, op, epoch, "COMMITTED", 8, 409);
        invalidate(1, UUID.randomUUID(), epoch, 8, 409);
        unavailable(1);
        stock.set(9);
        complete(1, op, restarted, "COMMITTED", 8, 200);
        info(1, 9);
    }

    @Test
    void bootstrapReusesTargetEpochAfterLostAckAndRestoresFences() throws Exception {
        UUID pending = UUID.randomUUID();
        var active = new AtomicReference<UUID>();
        var requested = new AtomicReference<UUID>();
        var attempts = new AtomicInteger();
        var mapper = new JsonMapper();
        catalog.createContext("/internal/catalog/cache-session", request -> {
            if (request.getRequestMethod().equals("GET")) {
                send(request, 200, "{\"epoch\":" + (active.get() == null ? "null" : "\"" + active.get() + "\"") + "}");
                return;
            }
            var body = mapper.readTree(request.getRequestBody());
            UUID incoming = UUID.fromString(body.path("epoch").stringValue());
            if (attempts.getAndIncrement() == 0) {
                assertThat(body.path("expectedEpoch").isNull()).isTrue();
                requested.set(incoming);
                active.set(incoming);
                send(request, 503, "{}");
            } else {
                assertThat(incoming).isEqualTo(requested.get());
                assertThat(body.path("expectedEpoch").stringValue()).isEqualTo(incoming.toString());
                send(request, 200, "{\"epoch\":\"" + incoming + "\",\"pending\":[{\"id\":1,\"operationId\":\""
                        + pending + "\",\"baseVersion\":7}]}");
            }
        });
        invalidate(1, UUID.randomUUID(), epoch, 7, 200);
        assertThat(coordinator.bootstrapNeeded(0)).isTrue();
        var bootstrap = new CacheSessionBootstrap(coordinator, origin.toString(), 1000, 2000, authentication);
        bootstrap.refresh();
        unavailable(1);
        unavailable(2);
        bootstrap.refresh();
        assertThat(attempts.get()).isEqualTo(2);
        unavailable(1);
        info(2, 10);
        stock.set(9);
        complete(1, pending, active.get(), "COMMITTED", 8, 200);
        info(1, 9);
    }

    @Test
    void failedRegistrationExhaustsRetriesAndLeavesReadsAndNotificationsClosed() throws Exception {
        var registrations = new AtomicInteger();
        catalog.createContext("/internal/catalog/cache-session", request -> {
            if (request.getRequestMethod().equals("GET")) {
                send(request, 200, "{\"epoch\":null}");
            } else {
                registrations.incrementAndGet();
                send(request, 503, "{}");
            }
        });
        UUID operation = UUID.randomUUID();
        invalidate(1, operation, epoch, 7, 200);
        assertThat(coordinator.bootstrapNeeded(0)).isTrue();
        var bootstrap = new CacheSessionBootstrap(coordinator, origin.toString(), 1000, 2000, authentication);
        for (int refresh = 0; refresh < 5; refresh++) {
            bootstrap.refresh();
        }
        assertThat(registrations.get()).isEqualTo(3);
        mvc.perform(get("/internal/health/ready")).andExpect(status().isServiceUnavailable());
        unavailable(1);
        unavailable(2);
        complete(1, operation, epoch, "COMMITTED", 8, 503);
        assertThat(reads.get()).isZero();
    }

    @Test
    void concurrentFenceRoundsKeepUnrelatedReadsAvailableWithoutReleasingOldReads() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int version = 0; version < 12; version++) {
                var started = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                hold = () -> {
                    started.countDown();
                    await(release);
                };
                var response = worker.submit(() -> mvc.perform(get("/info/1")).andReturn().getResponse());
                try {
                    await(started);
                    UUID operation = UUID.randomUUID();
                    invalidate(1, operation, epoch, version, 200);
                    info(2, 10);
                    stock.incrementAndGet();
                    complete(1, operation, epoch, "COMMITTED", version + 1, 200);
                } finally {
                    release.countDown();
                }
                assertThat(response.get(5, SECONDS).getStatus()).isEqualTo(503);
                assertThat(cache.get(1)).isNull();
            }
        } finally {
            worker.shutdownNow();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void metricsFollowOneHundredReadsAndAnInvalidationCycle(boolean enabled) throws Exception {
        mvc = frontend(enabled);
        assertThat(cache.metricsSnapshot().hitRatio()).isZero();
        for (int i = 0; i < 100; i++) {
            info(1, 10);
        }
        assertMetrics(enabled, 100, enabled ? 1 : 100, enabled ? 99 : 0, enabled ? 1 : 0, 0);
        UUID op = UUID.randomUUID();
        invalidate(1, op, epoch, 7, 200);
        stock.set(9);
        complete(1, op, epoch, "COMMITTED", 8, 200);
        info(1, 9);
        info(1, 9);
        assertMetrics(enabled, 102, enabled ? 2 : 102, enabled ? 100 : 0, enabled ? 2 : 0, 1);
    }

    @Test
    void unrelatedLruEvictionsDoNotEraseAFenceOrValidateAnOldResponse() throws Exception {
        info(2, 10);
        info(3, 10);
        var arrived = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        hold = () -> {
            arrived.countDown();
            await(release);
        };
        try {
            var response = worker.submit(() -> mvc.perform(get("/info/1")).andReturn().getResponse());
            await(arrived);
            info(4, 10);
            UUID operation = UUID.randomUUID();
            invalidate(1, operation, epoch, 7, 200);
            info(5, 10);
            unavailable(1);
            assertThat(cache.metricsSnapshot().evictions()).isEqualTo(2);
            assertThat(cache.metricsSnapshot().entries()).isEqualTo(2);
            release.countDown();
            assertThat(response.get(5, SECONDS).getStatus()).isEqualTo(503);
            unavailable(1);
            assertThat(cache.get(1)).isNull();
            stock.set(9);
            complete(1, operation, epoch, "COMMITTED", 8, 200);
            info(1, 9);
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    @Test
    void sessionTimeoutsMustBePositive() {
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CacheSessionBootstrap(coordinator, origin.toString(), 0, 1500, authentication));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> new CacheSessionBootstrap(coordinator, origin.toString(), 500, -1, authentication));
        assertThat(new CacheSessionBootstrap(coordinator, origin.toString(), 500, 1500, authentication)).isNotNull();
    }

    private void assertMetrics(boolean enabled, int clients, int backend, int hits, int misses, int invalidations) {
        var metrics = cache.metricsSnapshot();
        assertThat(reads.get()).isEqualTo(backend);
        assertThat(metrics.backendRequests()).isEqualTo(backend);
        assertThat(metrics.hits()).isEqualTo(hits);
        assertThat(metrics.misses()).isEqualTo(misses);
        assertThat(metrics.insertions()).isEqualTo(misses);
        assertThat(metrics.invalidations()).isEqualTo(invalidations);
        assertThat(metrics.disabledBypasses()).isEqualTo(enabled ? 0 : clients);
        assertThat(metrics.evictions()).isZero();
        assertThat(metrics.entries()).isEqualTo(enabled ? 1 : 0);
        assertThat(metrics.backendNanos()).isPositive();
        if (invalidations > 0) {
            assertThat(metrics.invalidationNanos()).isPositive();
        }
        assertThat(metrics.hitRatio()).isEqualTo(enabled ? (double) hits / (hits + misses) : 0);
        System.out.printf("A10 cache=%s clients=%d Catalog=%d hits=%d misses=%d invalidations=%d evictions=%d failures=0 ratio=%.6f%n",
                enabled, clients, reads.get(), metrics.hits(), metrics.misses(), metrics.invalidations(),
                metrics.evictions(), metrics.hitRatio());
    }

    private MockMvc frontend(boolean enabled) {
        var client = new AppConfig().restTemplate(Duration.ofSeconds(1), Duration.ofSeconds(8));
        return MockMvcBuilders.standaloneSetup(new FrontendController(new FrontendService(client,
                        new BackendReplicas(List.of(origin.resolve("/api/catalog")), List.of(origin)),
                        cache, coordinator, enabled)), new CacheNotificationController(coordinator)).build();
    }

    private void info(int id, int quantity) throws Exception {
        mvc.perform(get("/info/" + id)).andExpect(status().isOk())
                .andExpect(jsonPath("$.quantity").value(quantity));
    }

    private void unavailable(int id) throws Exception {
        mvc.perform(get("/info/" + id)).andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(MediaType.APPLICATION_JSON));
    }

    private void invalidate(int id, UUID op, UUID session, long version, int status) throws Exception {
        notify("invalidate", id, op, session, "\"baseVersion\":" + version, status);
    }

    private void complete(int id, UUID op, UUID session, String outcome, long version, int status) throws Exception {
        notify("complete", id, op, session, "\"outcome\":\"" + outcome + "\",\"version\":" + version, status);
    }

    private void notify(String action, int id, UUID op, UUID session, String fields, int status) throws Exception {
        mvc.perform(post("/internal/cache/" + action + "/" + id).header("Idempotency-Key", op)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"operationId\":\"" + op + "\",\"epoch\":\"" + session + "\"," + fields + "}"))
                .andExpect(status().is(status));
    }

    private static void await(CountDownLatch latch) {
        try {
            assertThat(latch.await(5, SECONDS)).isTrue();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError(ex);
        }
    }

    private static void send(HttpExchange exchange, int status, String json) throws IOException {
        try (exchange) {
            byte[] bytes = json.getBytes(UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
        }
    }
}
