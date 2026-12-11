package dos.catalogserver;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.util.Map;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpHandler;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

final class ProtocolStub implements AutoCloseable {
    private static final JsonMapper JSON = JsonMapper.builder().build();
    final HttpServer server;

    ProtocolStub() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    String origin() {
        return CatalogFixture.origin(server.getAddress().getPort());
    }

    void on(String path, HttpHandler action) {
        server.createContext(path, exchange -> {
            try (exchange) {
                action.handle(exchange);
            }
        });
    }

    static JsonNode body(HttpExchange exchange) {
        return JSON.readTree(exchange.getRequestBody());
    }

    static void send(HttpExchange exchange, int status, Object value) throws IOException {
        byte[] data = JSON.writeValueAsBytes(value);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, data.length);
        exchange.getResponseBody().write(data);
    }

    static void cacheAck(HttpExchange exchange, JsonNode body, String state) throws IOException {
        send(exchange, 200, Map.of("operationId", body.path("operationId").stringValue(),
                "epoch", body.path("epoch").stringValue(), "state", state));
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
