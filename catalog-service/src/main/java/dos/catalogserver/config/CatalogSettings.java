package dos.catalogserver.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public class CatalogSettings {
    private final String id;
    private final URI peer;
    private final URI coordinator;
    private final URI frontend;
    private final Duration connectTimeout;
    private final Duration internalTimeout;
    private final Duration forwardTimeout;

    public CatalogSettings(@Value("${catalog.replica-id}") String id,
                           @Value("${COORDINATOR_BASE_URL:}") String coordinator,
                           @Value("${PEER_BASE_URL:}") String peer,
                           @Value("${FRONTEND_BASE_URL:}") String frontend,
                           @Value("${HTTP_CONNECT_TIMEOUT_MS:500}") long connectMillis,
                           @Value("${HTTP_INTERNAL_TIMEOUT_MS:1500}") long internalMillis,
                           @Value("${HTTP_CATALOG_WRITE_TIMEOUT_MS:15000}") long forwardMillis) {
        if (!"catalog-1".equals(id) && !"catalog-2".equals(id)) {
            throw new IllegalArgumentException("REPLICA_ID must be catalog-1 or catalog-2");
        }
        this.id = id;
        this.peer = origin(peer);
        this.coordinator = origin(coordinator);
        this.frontend = origin(frontend);
        if ((this.peer == null) != (this.coordinator == null)
                || (secondary() && this.peer == null)
                || (this.peer != null && secondary() != this.peer.equals(this.coordinator))) {
            throw new IllegalArgumentException("Configure the other Catalog as peer and catalog-1 as coordinator");
        }
        if (connectMillis <= 0 || internalMillis <= 0 || forwardMillis <= 0) {
            throw new IllegalArgumentException("Catalog HTTP timeouts must be positive");
        }
        connectTimeout = Duration.ofMillis(connectMillis);
        internalTimeout = Duration.ofMillis(internalMillis);
        forwardTimeout = Duration.ofMillis(forwardMillis);
    }

    public String id() { return id; }
    public URI peer() { return peer; }
    public URI coordinator() { return coordinator; }
    public URI frontend() { return frontend; }
    public boolean secondary() { return "catalog-2".equals(id); }
    public Duration connectTimeout() { return connectTimeout; }
    public Duration internalTimeout() { return internalTimeout; }
    public Duration forwardTimeout() { return forwardTimeout; }

    private static URI origin(String value) {
        if (value.isBlank()) {
            return null;
        }
        URI supplied = URI.create(value.strip());
        if (!("http".equalsIgnoreCase(supplied.getScheme()) || "https".equalsIgnoreCase(supplied.getScheme()))
                || supplied.getHost() == null || supplied.getUserInfo() != null
                || supplied.getRawQuery() != null || supplied.getRawFragment() != null
                || !supplied.getRawPath().matches("/*") || supplied.getPort() == 0 || supplied.getPort() > 65535
                || supplied.getRawAuthority().endsWith(":")) {
            throw new IllegalArgumentException("Catalog service URLs must be HTTP(S) origins");
        }
        return supplied.resolve("/");
    }
}
