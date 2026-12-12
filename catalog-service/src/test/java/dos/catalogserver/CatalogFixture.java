package dos.catalogserver;

import dos.catalogserver.Model.CatalogProtocol.Registration;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import tools.jackson.databind.JsonNode;

final class CatalogFixture implements AutoCloseable {
    static final String TOKEN = UUID.randomUUID().toString();
    record Reply(int status, JsonNode body) { }

    final ConfigurableApplicationContext context;
    final JdbcTemplate db;
    final RestClient http;
    final int port;

    CatalogFixture(Path database, int requestedPort, String... settings) {
        var arguments = new ArrayList<>(List.of("--server.port=" + requestedPort, "--server.address=127.0.0.1",
                "--spring.datasource.url=jdbc:sqlite:" + database, "--spring.main.banner-mode=off",
                "--INTERNAL_SERVICE_TOKEN=" + TOKEN));
        arguments.addAll(List.of(settings));
        context = new SpringApplicationBuilder(CatalogServerApplication.class).run(arguments.toArray(String[]::new));
        db = context.getBean(JdbcTemplate.class);
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
        http = RestClient.create(origin(port));
    }

    static int availablePort() throws IOException {
        try (var socket = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
            return socket.getLocalPort();
        }
    }

    static String origin(int port) {
        return "http://127.0.0.1:" + port;
    }

    Reply update(int id, UUID key, String body) {
        return http.put().uri("/api/catalog/update/{id}", id).header("Idempotency-Key", key.toString())
                .header("Content-Type", "application/json").body(body).exchange(CatalogFixture::reply);
    }

    Reply decrement(int id, UUID key) {
        return http.post().uri("/api/catalog/decrement/{id}", id).header("Idempotency-Key", key.toString())
                .exchange(CatalogFixture::reply);
    }

    Reply get(String path) {
        var request = http.get().uri(path);
        if (path.startsWith("/internal/catalog/")) {
            request.header("X-Internal-Service-Token", TOKEN);
        }
        return request.exchange(CatalogFixture::reply);
    }

    Reply register(UUID expected, UUID epoch) {
        return http.post().uri("/internal/catalog/cache-session").header("Content-Type", "application/json")
                .header("X-Internal-Service-Token", TOKEN)
                .body(new Registration(expected, epoch)).exchange(CatalogFixture::reply);
    }

    Reply apply(UUID operation, UUID key, String body) {
        return http.put().uri("/internal/catalog/operations/{id}", operation)
                .header("Content-Type", "application/json").header("Idempotency-Key", key.toString())
                .header("X-Internal-Service-Token", TOKEN)
                .body(body).exchange(CatalogFixture::reply);
    }

    int stock(int id) {
        return db.queryForObject("SELECT quantity FROM books WHERE id=?", Integer.class, id);
    }

    static Reply reply(org.springframework.http.HttpRequest request,
                       RestClient.RequestHeadersSpec.ConvertibleClientHttpResponse response) throws IOException {
        return new Reply(response.getStatusCode().value(), response.bodyTo(JsonNode.class));
    }

    @Override
    public void close() {
        context.close();
    }
}
