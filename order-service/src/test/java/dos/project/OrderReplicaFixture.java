package dos.project;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static java.nio.charset.StandardCharsets.UTF_8;

final class OrderReplicaFixture implements AutoCloseable {
    final String token = UUID.randomUUID().toString();
    final AtomicInteger decrementRequests = new AtomicInteger();
    final AtomicInteger decrements = new AtomicInteger();
    final AtomicInteger applyRequests = new AtomicInteger();
    final Map<UUID, Integer> catalogKeys = new ConcurrentHashMap<>();
    final Map<Integer, AtomicInteger> books = new ConcurrentHashMap<>();
    final int coordinatorPort;
    final int peerPort;
    final HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build();
    final Path directory;
    final ExecutorService workers = Executors.newCachedThreadPool();
    final HttpServer catalog;
    final HttpServer peerProxy;
    ConfigurableApplicationContext coordinator;
    ConfigurableApplicationContext peer;
    volatile Runnable beforePeerAck = () -> { };
    volatile Runnable beforeCatalogLookup = () -> { };
    volatile Runnable afterDecrement = () -> { };
    volatile boolean dropNextPeerAck;
    volatile boolean dropNextCatalogReply;
    volatile boolean catalogReplayEnabled;
    volatile boolean catalogUnavailable;
    int peerTimeoutMillis = 2500;

    OrderReplicaFixture(Path directory) throws IOException {
        this.directory = directory;
        try (var first = new ServerSocket(0); var second = new ServerSocket(0)) {
            coordinatorPort = first.getLocalPort();
            peerPort = second.getLocalPort();
            catalog = server(this::catalogRequest);
            peerProxy = server(this::proxyApply);
        }
    }

    private HttpServer server(com.sun.net.httpserver.HttpHandler handler) throws IOException {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", handler);
        server.setExecutor(workers);
        server.start();
        return server;
    }

    void startCoordinator() {
        coordinator = start("order-1", coordinatorPort, peerProxy.getAddress().getPort());
    }

    void startPeer() {
        peer = start("order-2", peerPort, coordinatorPort);
    }

    private ConfigurableApplicationContext start(String id, int port, int remotePort) {
        return new SpringApplicationBuilder(DosApplication.class)
                .run("--server.address=127.0.0.1", "--server.port=" + port,
                        "--spring.datasource.url=jdbc:sqlite:" + directory.resolve(id + ".db"),
                        "--order.replication.enabled=true", "--order.replica-id=" + id,
                        "--INTERNAL_SERVICE_TOKEN=" + token,
                        "--order.coordinator-base-url=" + origin(coordinatorPort),
                        "--order.peer-base-url=" + origin(remotePort),
                        "--catalog.coordinator-base-url=" + origin(catalog.getAddress().getPort()),
                        "--catalog.read-timeout=3s", "--HTTP_INTERNAL_TIMEOUT_MS=" + peerTimeoutMillis,
                        "--HTTP_CATALOG_WRITE_TIMEOUT_MS=1500", "--HTTP_ORDER_WRITE_TIMEOUT_MS=8000",
                        "--order.catalog-idempotent-retry-enabled=" + catalogReplayEnabled, "--spring.main.banner-mode=off");
    }

    HttpResponse<String> purchase(int port, int book, UUID key) throws Exception {
        var request = HttpRequest.newBuilder(origin(port).resolve("/api/order/purchase/" + book))
                .timeout(Duration.ofSeconds(10)).header("Idempotency-Key", key.toString())
                .POST(HttpRequest.BodyPublishers.noBody()).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> apply(int port, UUID key, String payload) throws Exception {
        var request = HttpRequest.newBuilder(origin(port).resolve("/internal/order/operations/" + key))
                .timeout(Duration.ofSeconds(4)).header("Idempotency-Key", key.toString())
                .header("X-Internal-Service-Token", token)
                .header("Content-Type", "application/json").PUT(HttpRequest.BodyPublishers.ofString(payload)).build();
        return client.send(request, HttpResponse.BodyHandlers.ofString());
    }

    List<Map<String, Object>> logicalRows(boolean first) {
        var context = first ? coordinator : peer;
        return context.getBean(JdbcTemplate.class).queryForList("""
                SELECT operation_id,order_id,book_id,title,purchased_at FROM order_operations
                WHERE state IN ('SUCCEEDED','APPLIED') ORDER BY operation_id
                """);
    }

    JdbcTemplate database(boolean first) {
        return (first ? coordinator : peer).getBean(JdbcTemplate.class);
    }

    String state(UUID key) {
        return database(true).queryForObject("SELECT state FROM order_operations WHERE operation_id=?",
                String.class, key.toString());
    }

    static URI origin(int port) {
        return URI.create("http://127.0.0.1:" + port);
    }

    private void catalogRequest(HttpExchange exchange) throws IOException {
        try (exchange) {
            if (catalogUnavailable) {
                send(exchange, 503, "{\"error\":\"Unavailable\"}");
                return;
            }
            String path = exchange.getRequestURI().getPath();
            int book = Integer.parseInt(path.substring(path.lastIndexOf('/') + 1));
            var stock = books.get(book);
            if (stock == null) {
                send(exchange, 404, "{\"error\":\"Book not found\"}");
            } else if (exchange.getRequestMethod().equals("GET")) {
                int snapshot = stock.get();
                beforeCatalogLookup.run();
                send(exchange, 200, book(book, snapshot));
            } else {
                decrementRequests.incrementAndGet();
                UUID key = UUID.fromString(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
                Integer remaining = catalogKeys.get(key);
                if (remaining == null) {
                    int before = stock.getAndUpdate(n -> n > 0 ? n - 1 : n);
                    remaining = before > 0 ? before - 1 : -1;
                    catalogKeys.put(key, remaining);
                    if (before > 0) {
                        decrements.incrementAndGet();
                    }
                }
                if (remaining < 0) {
                    send(exchange, 409, "{\"error\":\"Item out of stock\"}");
                } else {
                    afterDecrement.run();
                    if (dropNextCatalogReply) {
                        dropNextCatalogReply = false;
                        send(exchange, 504, "{\"code\":\"WRITE_PENDING\"}");
                    } else {
                        send(exchange, 200, book(book, remaining));
                    }
                }
            }
        }
    }

    private void proxyApply(HttpExchange exchange) throws IOException {
        try (exchange) {
            applyRequests.incrementAndGet();
            UUID key = UUID.fromString(exchange.getRequestHeaders().getFirst("Idempotency-Key"));
            var response = apply(peerPort, key, new String(exchange.getRequestBody().readAllBytes(), UTF_8));
            beforePeerAck.run();
            if (dropNextPeerAck) {
                dropNextPeerAck = false;
                send(exchange, 504, "{}");
            } else {
                send(exchange, response.statusCode(), response.body());
            }
        } catch (Exception ex) {
            exchange.close();
        }
    }

    private static String book(int id, int quantity) {
        return "{\"title\":\"Book " + id + "\",\"quantity\":" + quantity + ",\"price\":40}";
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    void stopPeer() {
        if (peer != null) {
            peer.close();
            peer = null;
        }
    }

    void stopCoordinator() {
        if (coordinator != null) {
            coordinator.close();
            coordinator = null;
        }
    }

    @Override
    public void close() {
        stopCoordinator();
        stopPeer();
        catalog.stop(0);
        peerProxy.stop(0);
        workers.shutdownNow();
    }
}
