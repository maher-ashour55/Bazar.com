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
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
class FrontendReplicaRoutingTests {
    private static final String SEARCH = "GET /api/catalog/search/distributed%20systems";
    private static final String INFO = "GET /api/catalog/info/2";
    private static final String PURCHASE = "POST /api/order/purchase/2";

    private final List<BackendStub> stubs = new ArrayList<>();
    private BackendStub catalogOne;
    private BackendStub catalogTwo;
    private BackendStub orderOne;
    private BackendStub orderTwo;
    private MockMvc mvc;

    @BeforeEach
    void setUp() throws IOException {
        catalogOne = stub("catalog-1");
        catalogTwo = stub("catalog-2");
        orderOne = stub("order-1");
        orderTwo = stub("order-2");
        mvc = createFrontend(catalogOne.origin() + "," + catalogTwo.origin(),
                orderOne.origin() + "," + orderTwo.origin(), Duration.ofSeconds(3));
    }

    @AfterEach
    void stopServers() {
        stubs.forEach(BackendStub::close);
    }

    @Test
    void alternatesSearchInfoAndPurchaseAndKeepsGroupsIndependent(CapturedOutput output) throws Exception {
        search("catalog-1");
        purchase("order-1");
        search("catalog-2");
        purchase("order-2");
        info("catalog-1");
        purchase("order-1");
        info("catalog-2");
        purchase("order-2");

        assertThat(catalogOne.requests).containsExactly(SEARCH, INFO);
        assertThat(catalogTwo.requests).containsExactly(SEARCH, INFO);
        assertThat(orderOne.requests).containsExactly(PURCHASE, PURCHASE);
        assertThat(orderTwo.requests).containsExactly(PURCHASE, PURCHASE);
        assertThat(output).contains("replica=127.0.0.1:" + catalogTwo.port(),
                "replica=127.0.0.1:" + orderTwo.port());
    }

    @Test
    void distributesTwoHundredSequentialRequestsPerGroupExactlyEvenly() throws Exception {
        for (int i = 0; i < 200; i++) {
            boolean first = i % 2 == 0;
            info(first ? "catalog-1" : "catalog-2");
            purchase(first ? "order-1" : "order-2");
        }

        assertGroup("Sequential Catalog", catalogOne, catalogTwo, INFO, 100);
        assertGroup("Sequential Order", orderOne, orderTwo, PURCHASE, 100);
    }

    @Test
    void concurrentHttpRequestsReachOnlyTheConfiguredReplicas() throws Exception {
        var workers = Executors.newFixedThreadPool(8);
        var start = new CountDownLatch(1);
        List<Future<Void>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 24; i++) {
                results.add(workers.submit(() -> {
                    assertThat(start.await(5, SECONDS)).isTrue();
                    mvc.perform(get("/info/2")).andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON));
                    mvc.perform(post("/purchase/2")).andExpect(status().isOk())
                            .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON));
                    return null;
                }));
            }
            start.countDown();
            for (Future<Void> result : results) {
                result.get(15, SECONDS);
            }
            assertGroup("Concurrent HTTP Catalog", catalogOne, catalogTwo, INFO, 12);
            assertGroup("Concurrent HTTP Order", orderOne, orderTwo, PURCHASE, 12);
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void connectionFailureLeavesNextCatalogRequestOnTheOtherReplica() throws Exception {
        catalogOne.close();

        mvc.perform(get("/info/2")).andExpect(status().isServiceUnavailable())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON));
        assertThat(catalogTwo.requests).isEmpty();
        info("catalog-2");
        assertThat(catalogTwo.requests).containsExactly(INFO);
    }

    @Test
    void timedOutPurchaseIsSentOnceAndNextPurchaseAdvancesToTheOtherReplica() throws Exception {
        mvc = createFrontend(catalogOne.origin() + "," + catalogTwo.origin(),
                orderOne.origin() + "," + orderTwo.origin(), Duration.ofMillis(800));
        var finish = new CountDownLatch(1);
        orderOne.pauseResponse = finish;
        String key = UUID.randomUUID().toString();
        try {
            mvc.perform(post("/purchase/2").header("Idempotency-Key", key)).andExpect(status().isGatewayTimeout())
                    .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                    .andExpect(header().string("Idempotency-Key", key));
            assertThat(orderOne.requests).containsExactly(PURCHASE);
            assertThat(orderTwo.requests).isEmpty();
            mvc.perform(post("/purchase/2").header("Idempotency-Key", key)).andExpect(status().isOk())
                    .andExpect(header().string("Idempotency-Key", key))
                    .andExpect(jsonPath("$.message").value("bought book order-2"));
            assertThat(orderTwo.requests).containsExactly(PURCHASE);
            assertThat(orderOne.purchaseKeys).containsExactly(key);
            assertThat(orderTwo.purchaseKeys).containsExactly(key);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void jsonConflictFromTheSelectedReplicaIsForwardedWithoutASecondAttempt() throws Exception {
        orderOne.conflict = true;
        mvc.perform(post("/purchase/2")).andExpect(status().isConflict())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Item out of stock"));
        assertThat(orderOne.requests).containsExactly(PURCHASE);
        assertThat(orderTwo.requests).isEmpty();
        purchase("order-2");
    }

    @Test
    void aSingleConfiguredReplicaReceivesEveryRequestForItsGroup() throws Exception {
        mvc = createFrontend(catalogOne.origin(), orderOne.origin(), Duration.ofSeconds(3));
        search("catalog-1");
        info("catalog-1");
        String firstKey = purchase("order-1");
        String secondKey = purchase("order-1");
        assertThat(UUID.fromString(firstKey)).isNotEqualTo(UUID.fromString(secondKey));
        assertThat(orderOne.purchaseKeys).containsExactly(firstKey, secondKey);
        assertThat(catalogOne.requests).containsExactly(SEARCH, INFO);
        assertThat(orderOne.requests).containsExactly(PURCHASE, PURCHASE);
        assertThat(catalogTwo.requests).isEmpty();
        assertThat(orderTwo.requests).isEmpty();
    }

    private void search(String replica) throws Exception {
        mvc.perform(get("/search/{topic}", "distributed systems")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$[0].title").value(replica));
    }

    private void info(String replica) throws Exception {
        mvc.perform(get("/info/2")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.title").value(replica));
    }

    private String purchase(String replica) throws Exception {
        return mvc.perform(post("/purchase/2")).andExpect(status().isOk())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("bought book " + replica))
                .andReturn().getResponse().getHeader("Idempotency-Key");
    }

    private BackendStub stub(String name) throws IOException {
        BackendStub stub = new BackendStub(name);
        stubs.add(stub);
        return stub;
    }

    private static void assertGroup(String name, BackendStub first, BackendStub second,
                                    String request, int expectedPerReplica) {
        assertThat(first.requests).hasSize(expectedPerReplica).containsOnly(request);
        assertThat(second.requests).hasSize(expectedPerReplica).containsOnly(request);
        System.out.printf("%s: replica-1=%d replica-2=%d failures=0%n",
                name, first.requests.size(), second.requests.size());
    }

    private static MockMvc createFrontend(String catalogs, String orders, Duration readTimeout) {
        var environment = new org.springframework.mock.env.MockEnvironment()
                .withProperty("catalog.replica-urls", catalogs)
                .withProperty("order.replica-urls", orders);
        var config = new AppConfig();
        var cache = new BookInfoCache(new JsonMapper(), 256);
        var service = new FrontendService(config.restTemplate(Duration.ofSeconds(1), readTimeout),
                config.backendReplicas(environment), cache, new CacheWriteCoordinator(cache, false), false);
        return MockMvcBuilders.standaloneSetup(new FrontendController(service))
                .setControllerAdvice(new FrontendErrorHandler()).build();
    }

    private static final class BackendStub {
        private final String name;
        private final HttpServer server;
        private final List<String> requests = new CopyOnWriteArrayList<>();
        private final List<String> purchaseKeys = new CopyOnWriteArrayList<>();
        private volatile CountDownLatch pauseResponse;
        private volatile boolean conflict;
        private boolean closed;

        BackendStub(String name) throws IOException {
            this.name = name;
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", this::reply);
            server.start();
        }

        int port() {
            return server.getAddress().getPort();
        }

        String origin() {
            return "http://127.0.0.1:" + port();
        }

        void close() {
            if (!closed) {
                server.stop(0);
                closed = true;
            }
        }

        private void reply(HttpExchange exchange) throws IOException {
            try (exchange) {
                String request = exchange.getRequestMethod() + " " + exchange.getRequestURI();
                requests.add(request);
                if (PURCHASE.equals(request)) {
                    purchaseKeys.add(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                }
                CountDownLatch pause = pauseResponse;
                if (pause != null) {
                    try {
                        pause.await(5, SECONDS);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                    return;
                }

                String body = switch (request) {
                    case SEARCH -> name.startsWith("catalog") ? "[{\"id\":2,\"title\":\"" + name + "\"}]" : null;
                    case INFO -> name.startsWith("catalog") ? "{\"title\":\"" + name + "\",\"quantity\":1,\"price\":50}" : null;
                    case PURCHASE -> name.startsWith("order") ? "{\"message\":\"bought book " + name + "\"}" : null;
                    default -> null;
                };
                int status = body == null ? 404 : 200;
                if (conflict && PURCHASE.equals(request) && status == 200) {
                    status = 409;
                    body = "{\"error\":\"Item out of stock\"}";
                }
                byte[] response = (body == null ? "{\"error\":\"Unexpected endpoint\"}" : body)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(status, response.length);
                exchange.getResponseBody().write(response);
            }
        }
    }
}
