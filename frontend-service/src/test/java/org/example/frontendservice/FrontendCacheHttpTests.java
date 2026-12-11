package org.example.frontendservice;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.example.frontendservice.Controller.FrontendController;
import org.example.frontendservice.Controller.FrontendErrorHandler;
import org.example.frontendservice.Service.BookInfoCache;
import org.example.frontendservice.Service.CacheWriteCoordinator;
import org.example.frontendservice.Service.FrontendService;
import org.example.frontendservice.config.AppConfig;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.function.Function;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class FrontendCacheHttpTests {
    private static final String INFO = "GET /api/catalog/info/";
    private static final String SEARCH = "GET /api/catalog/search/distributed%20systems";
    private static final String PURCHASE = "POST /api/order/purchase/2";
    private static final String JSON = "application/json";
    private static final String BOOK_JSON = "application/vnd.bazar+json";

    private final List<Stub> stubs = new ArrayList<>();

    @AfterEach
    void closeStubs() {
        stubs.forEach(Stub::close);
    }

    @Test
    void firstLookupCachesExactResponseAndHitsDoNotAdvanceCatalogOrOrder() throws Exception {
        Fixture f = fixture(true);
        String first = info(f.mvc(), "2", "catalog-1 book 2");
        assertThat(info(f.mvc(), "02", "catalog-1 book 2")).isEqualTo(first);
        purchase(f.mvc(), "order-1");
        info(f.mvc(), "3", "catalog-2 book 3");
        f.mvc().perform(get("/search/{topic}", "distributed systems")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("catalog-1"));
        info(f.mvc(), "2", "catalog-1 book 2");
        info(f.mvc(), "3", "catalog-2 book 3");
        purchase(f.mvc(), "order-2");
        f.c2.reply = request -> new Reply(404, JSON, "{\"error\":\"Missing book\"}");
        f.mvc().perform(get("/info/8")).andExpect(status().isNotFound())
                .andExpect(content().contentType(JSON));
        info(f.mvc(), "2", "catalog-1 book 2");

        assertThat(f.c1.requests).containsExactly(INFO + "2", SEARCH);
        assertThat(f.c2.requests).containsExactly(INFO + "3", INFO + "8");
        assertThat(f.o1.requests).containsExactly(PURCHASE);
        assertThat(f.o2.requests).containsExactly(PURCHASE);
        var metrics = f.cache().metricsSnapshot();
        assertThat(metrics.hits()).isEqualTo(4);
        assertThat(metrics.misses()).isEqualTo(3);
        assertThat(metrics.backendRequests()).isEqualTo(3);
        assertThat(metrics.evictions()).isZero();
        assertThat(metrics.hitRatio()).isEqualTo(4.0 / 7);
        System.out.println("Mixed frontend: clients=10 Catalog=2/2 Order=1/1 hits=4 misses=3 evictions=0 failures=1");
    }

    @Test
    void searchAndPurchasesStayUncachedWhileInfoIsCached() throws Exception {
        Fixture f = fixture(true);
        info(f.mvc(), "2", "catalog-1 book 2");
        f.mvc().perform(get("/search/{topic}", "distributed systems")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("catalog-2"));
        f.mvc().perform(get("/search/{topic}", "distributed systems")).andExpect(status().isOk())
                .andExpect(jsonPath("$[0].title").value("catalog-1"));
        for (String order : List.of("order-1", "order-2", "order-1")) {
            purchase(f.mvc(), order);
        }
        assertThat(f.c1.requests).containsExactly(INFO + "2", SEARCH);
        assertThat(f.c2.requests).containsExactly(SEARCH);
        assertThat(f.o1.requests).containsExactly(PURCHASE, PURCHASE);
        assertThat(f.o2.requests).containsExactly(PURCHASE);
    }

    @ParameterizedTest
    @ValueSource(ints = {404, 409, 500, 503, 504})
    void backendHttpErrorsAreForwardedWithoutCaching(int code) throws Exception {
        Fixture f = fixture(true);
        f.c1.reply = request -> new Reply(code, JSON, "{\"error\":\"Backend error\"}");

        f.mvc().perform(get("/info/2")).andExpect(status().is(code))
                .andExpect(content().contentType(JSON))
                .andExpect(jsonPath("$.error").isString());
        assertRecovered(f);
        assertThat(f.c1.requests).containsExactly(INFO + "2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "[]", "{\"title\":\"Missing quantity\",\"price\":10}",
            "{\"id\":7,\"title\":\"Inconsistent ID\",\"quantity\":1,\"price\":10}"})
    void invalidSuccessBodiesAreForwardedButNeverStored(String body) throws Exception {
        Fixture f = fixture(true);
        f.c1.reply = request -> new Reply(200, BOOK_JSON, body);

        f.mvc().perform(get("/info/2")).andExpect(status().isOk())
                .andExpect(content().contentType(BOOK_JSON)).andExpect(content().string(body));
        assertRecovered(f);
        assertThat(f.c1.requests).containsExactly(INFO + "2");
    }

    @Test
    void connectionFailureIsNotCachedAndTheNextReplicaCanPopulate() throws Exception {
        Fixture f = fixture(true);
        f.c1.close();
        f.mvc().perform(get("/info/2")).andExpect(status().isServiceUnavailable())
                .andExpect(content().contentType(JSON));
        assertRecovered(f);
    }

    @Test
    void catalogTimeoutIsNotCachedAndTheNextReplicaCanPopulate() throws Exception {
        Fixture f = fixture(true, Duration.ofMillis(800));
        var release = new CountDownLatch(1);
        f.c1.beforeReply = request -> await(release);
        try {
            f.mvc().perform(get("/info/2")).andExpect(status().isGatewayTimeout())
                    .andExpect(content().contentType(JSON));
            assertRecovered(f);
            assertThat(f.c1.requests).containsExactly(INFO + "2");
        } finally {
            release.countDown();
        }
    }

    @Test
    void timedOutPurchaseDoesNotRetryEvenWhenCachingIsEnabled() throws Exception {
        Fixture f = fixture(true, Duration.ofMillis(800));
        info(f.mvc(), "2", "catalog-1 book 2");
        var release = new CountDownLatch(1);
        f.o1.beforeReply = request -> await(release);
        try {
            f.mvc().perform(post("/purchase/2")).andExpect(status().isGatewayTimeout());
            assertThat(f.o1.requests).containsExactly(PURCHASE);
            assertThat(f.o2.requests).isEmpty();
            purchase(f.mvc(), "order-2");
            assertThat(f.o2.requests).containsExactly(PURCHASE);
        } finally {
            release.countDown();
        }
    }

    @Test
    void invalidBookIdDoesNotRequestOrAdvanceCatalog() throws Exception {
        Fixture f = fixture(true);
        f.mvc().perform(get("/info/0")).andExpect(status().isBadRequest());
        f.mvc().perform(get("/info/abc")).andExpect(status().isBadRequest());
        info(f.mvc(), "2", "catalog-1 book 2");
        assertThat(f.c1.requests).containsExactly(INFO + "2");
        assertThat(f.c2.requests).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void functionalExperimentCountsBackendCallsForOneHundredLookups(boolean enabled) throws Exception {
        Fixture f = fixture(enabled);
        for (int i = 0; i < 100; i++) {
            info(f.mvc(), "2", enabled || i % 2 == 0 ? "catalog-1 book 2" : "catalog-2 book 2");
        }
        assertThat(f.c1.requests).hasSize(enabled ? 1 : 50).containsOnly(INFO + "2");
        if (enabled) {
            assertThat(f.c2.requests).isEmpty();
        } else {
            assertThat(f.c2.requests).hasSize(50).containsOnly(INFO + "2");
        }
        int backendCalls = f.c1.requests.size() + f.c2.requests.size();
        var metrics = f.cache().metricsSnapshot();
        assertThat(metrics.backendRequests()).isEqualTo(backendCalls);
        assertThat(metrics.hits()).isEqualTo(enabled ? 99 : 0);
        assertThat(metrics.misses()).isEqualTo(enabled ? 1 : 0);
        assertThat(metrics.disabledBypasses()).isEqualTo(enabled ? 0 : 100);
        assertThat(metrics.evictions()).isZero();
        System.out.printf("Cache enabled=%s clients=100 Catalog=%d avoided=%d failures=0%n",
                enabled, backendCalls, 100 - backendCalls);
    }

    @Test
    void concurrentCacheHitsDoNotCallCatalogAgain() throws Exception {
        Fixture f = fixture(true);
        info(f.mvc(), "2", "catalog-1 book 2");
        var workers = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        List<Future<?>> tasks = new ArrayList<>();
        try {
            for (int i = 0; i < 24; i++) {
                tasks.add(workers.submit(() -> {
                    await(start);
                    info(f.mvc(), "2", "catalog-1 book 2");
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> task : tasks) {
                task.get(10, SECONDS);
            }
        } finally {
            workers.shutdownNow();
        }
        assertThat(f.c1.requests).containsExactly(INFO + "2");
        assertThat(f.c2.requests).isEmpty();
        System.out.println("Concurrent cache hits=24 additional Catalog requests=0 failures=0");
    }

    @ParameterizedTest
    @ValueSource(strings = {"2", "3"})
    void concurrentMissesCanCompleteForTheSameOrDifferentBooks(String secondId) throws Exception {
        Fixture f = fixture(true);
        var arrived = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var workers = Executors.newFixedThreadPool(2);
        java.util.function.Consumer<String> gate = request -> {
            arrived.countDown();
            await(release);
        };
        f.c1.beforeReply = gate;
        f.c2.beforeReply = gate;
        try {
            Future<String> first = workers.submit(() -> f.mvc().perform(get("/info/2")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            Future<String> second = workers.submit(() -> f.mvc().perform(get("/info/" + secondId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString());
            assertThat(arrived.await(5, SECONDS)).isTrue();
            release.countDown();
            String firstBody = first.get(5, SECONDS);
            String secondBody = second.get(5, SECONDS);
            assertThat(firstBody).contains("book 2");
            assertThat(secondBody).contains("book " + secondId);

            String cachedFirst = f.mvc().perform(get("/info/2")).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            String cachedSecond = f.mvc().perform(get("/info/" + secondId)).andExpect(status().isOk())
                    .andReturn().getResponse().getContentAsString();
            if (secondId.equals("2")) {
                assertThat(cachedFirst).isIn(firstBody, secondBody).isEqualTo(cachedSecond);
            } else {
                assertThat(cachedFirst).isEqualTo(firstBody);
                assertThat(cachedSecond).isEqualTo(secondBody);
            }
            assertThat(f.c1.requests).hasSize(1);
            assertThat(f.c2.requests).hasSize(1);
            System.out.printf("Concurrent misses for IDs 2 and %s: Catalog requests=2 failures=0%n", secondId);
        } finally {
            release.countDown();
            workers.shutdownNow();
        }
    }

    private static void assertRecovered(Fixture f) throws Exception {
        info(f.mvc(), "2", "catalog-2 book 2");
        info(f.mvc(), "2", "catalog-2 book 2");
        assertThat(f.c2.requests).containsExactly(INFO + "2");
    }

    private static String info(MockMvc mvc, String id, String title) throws Exception {
        return mvc.perform(get("/info/" + id)).andExpect(status().isOk())
                .andExpect(content().contentType(BOOK_JSON))
                .andExpect(jsonPath("$.title").value(title))
                .andExpect(jsonPath("$.quantity").value(1))
                .andExpect(jsonPath("$.price").value(25.5))
                .andExpect(jsonPath("$.edition").value("special"))
                .andReturn().getResponse().getContentAsString();
    }

    private static void purchase(MockMvc mvc, String replica) throws Exception {
        mvc.perform(post("/purchase/2")).andExpect(status().isOk()).andExpect(content().contentType(JSON))
                .andExpect(jsonPath("$.message").value("bought book " + replica));
    }

    private Fixture fixture(boolean enabled) throws IOException {
        return fixture(enabled, Duration.ofSeconds(3));
    }

    private Fixture fixture(boolean enabled, Duration timeout) throws IOException {
        Stub c1 = start("catalog-1");
        Stub c2 = start("catalog-2");
        Stub o1 = start("order-1");
        Stub o2 = start("order-2");
        var environment = new MockEnvironment()
                .withProperty("catalog.replica-urls", c1.origin + "," + c2.origin)
                .withProperty("order.replica-urls", o1.origin + "," + o2.origin);
        var config = new AppConfig();
        var cache = new BookInfoCache(new JsonMapper(), 256);
        var frontend = new FrontendService(config.restTemplate(Duration.ofSeconds(1), timeout),
                config.backendReplicas(environment), cache, new CacheWriteCoordinator(cache, false), enabled);
        MockMvc mvc = MockMvcBuilders.standaloneSetup(new FrontendController(frontend))
                .setControllerAdvice(new FrontendErrorHandler()).build();
        return new Fixture(mvc, c1, c2, o1, o2, cache);
    }

    private Stub start(String name) throws IOException {
        Stub stub = new Stub(name);
        stubs.add(stub);
        return stub;
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(8, SECONDS)) {
                throw new AssertionError("Fixture latch timed out");
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AssertionError("Fixture interrupted", ex);
        }
    }

    private record Fixture(MockMvc mvc, Stub c1, Stub c2, Stub o1, Stub o2, BookInfoCache cache) {
    }

    private record Reply(int status, String contentType, String body) {
    }

    private static final class Stub {
        final String origin;
        final List<String> requests = new CopyOnWriteArrayList<>();
        final HttpServer server;
        volatile Function<String, Reply> reply;
        volatile java.util.function.Consumer<String> beforeReply = request -> { };
        private boolean closed;

        Stub(String name) throws IOException {
            reply = request -> {
                if (name.startsWith("catalog") && request.startsWith(INFO)) {
                    return new Reply(200, BOOK_JSON, "{\"title\":\"" + name + " book "
                            + request.substring(INFO.length()) + "\",\"quantity\":1,\"price\":25.5,\"edition\":\"special\"}");
                }
                if (name.startsWith("catalog") && SEARCH.equals(request)) {
                    return new Reply(200, JSON, "[{\"id\":2,\"title\":\"" + name + "\"}]");
                }
                if (name.startsWith("order") && PURCHASE.equals(request)) {
                    return new Reply(200, JSON, "{\"message\":\"bought book " + name + "\"}");
                }
                return new Reply(404, JSON, "{\"error\":\"Unexpected endpoint\"}");
            };
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            origin = "http://127.0.0.1:" + server.getAddress().getPort();
            server.createContext("/", this::serve);
            server.start();
        }

        private void serve(HttpExchange exchange) throws IOException {
            try (exchange) {
                String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
                requests.add(request);
                beforeReply.accept(request);
                Reply result = reply.apply(request);
                byte[] body = result.body().getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", result.contentType());
                exchange.sendResponseHeaders(result.status(), body.length);
                exchange.getResponseBody().write(body);
            }
        }

        void close() {
            if (!closed) {
                server.stop(0);
                closed = true;
            }
        }
    }
}
