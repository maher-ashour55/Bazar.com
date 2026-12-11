package dos.project.config;

import java.net.URI;
import java.time.Duration;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

@Component
public final class OrderReplicaSettings {
    private final boolean enabled;
    private final String id;
    private final URI coordinator;
    private final URI peer;
    private final Duration connectTimeout;
    private final Duration replicationTimeout;
    private final Duration forwardTimeout;

    public OrderReplicaSettings(
            @Value("${order.replication.enabled:false}") boolean enabled,
            @Value("${order.replica-id:order-1}") String id,
            @Value("${order.coordinator-base-url:}") String coordinator,
            @Value("${order.peer-base-url:}") String peer,
            @Value("${spring.datasource.url}") String database,
            @Value("${server.port:8082}") int localPort,
            @Value("${HTTP_CONNECT_TIMEOUT_MS:500}") long connectMillis,
            @Value("${HTTP_INTERNAL_TIMEOUT_MS:1500}") long replicationMillis,
            @Value("${HTTP_ORDER_WRITE_TIMEOUT_MS:30000}") long forwardMillis) {
        this.enabled = enabled;
        if (!"order-1".equals(id) && !"order-2".equals(id)) {
            throw new IllegalArgumentException("order.replica-id must be order-1 or order-2");
        }
        this.id = id;
        this.connectTimeout = positive(connectMillis, "HTTP_CONNECT_TIMEOUT_MS");
        this.replicationTimeout = positive(replicationMillis, "HTTP_INTERNAL_TIMEOUT_MS");
        this.forwardTimeout = positive(Math.min(25_000, forwardMillis), "HTTP_ORDER_WRITE_TIMEOUT_MS");
        if (!enabled) {
            this.coordinator = null;
            this.peer = null;
            return;
        }
        if (!database.startsWith("jdbc:sqlite:") || database.equals("jdbc:sqlite:orders.db")
                || database.substring("jdbc:sqlite:".length()).isBlank()
                || database.toLowerCase(java.util.Locale.ROOT).contains(":memory:")
                || database.toLowerCase(java.util.Locale.ROOT).contains("mode=memory")) {
            throw new IllegalArgumentException("Replication requires an explicit, dedicated SQLite file");
        }
        this.coordinator = origin(coordinator, "order.coordinator-base-url");
        this.peer = origin(peer, "order.peer-base-url");
        boolean peerIsCoordinator = this.coordinator.equals(this.peer);
        if (pointsToSelf(this.peer, id, localPort) || (coordinator() ? peerIsCoordinator : !peerIsCoordinator)
                || (!coordinator() && pointsToSelf(this.coordinator, id, localPort))) {
            throw new IllegalArgumentException("Order replica URLs conflict with the fixed local role");
        }
    }

    public boolean enabled() { return enabled; }
    public String id() { return id; }
    public boolean coordinator() { return "order-1".equals(id); }
    public URI coordinatorUrl() { return coordinator; }
    public URI peerUrl() { return peer; }
    public Duration connectTimeout() { return connectTimeout; }
    public Duration replicationTimeout() { return replicationTimeout; }
    public Duration forwardTimeout() { return forwardTimeout; }

    public static URI origin(String value, String property) {
        try {
            URI url = URI.create(value.strip());
            String scheme = url.getScheme();
            if (("http".equalsIgnoreCase(scheme) || "https".equalsIgnoreCase(scheme))
                    && url.getHost() != null && url.getUserInfo() == null && url.getQuery() == null
                    && url.getFragment() == null && url.getRawPath().matches("/*")
                    && url.getPort() != 0 && url.getPort() <= 65535 && !url.getRawAuthority().endsWith(":")) {
                int standardPort = "https".equalsIgnoreCase(scheme) ? 443 : 80;
                return new URI(scheme.toLowerCase(java.util.Locale.ROOT), null, url.getHost(),
                        url.getPort() == standardPort ? -1 : url.getPort(), null, null, null);
            }
        } catch (IllegalArgumentException | java.net.URISyntaxException ex) {
            // Keep invalid values out of startup diagnostics.
        }
        throw new IllegalArgumentException(property + " must be an HTTP(S) origin");
    }

    private static boolean pointsToSelf(URI url, String id, int port) {
        String host = url.getHost();
        int effectivePort = url.getPort() != -1 ? url.getPort() : ("https".equals(url.getScheme()) ? 443 : 80);
        return id.equalsIgnoreCase(host) || (effectivePort == port
                && ("localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host) || "[::1]".equals(host)));
    }

    private static Duration positive(long value, String name) {
        if (value <= 0) {
            throw new IllegalArgumentException(name + " must be positive");
        }
        return Duration.ofMillis(value);
    }
}
