package org.example.frontendservice.Service;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.UUID;

import org.example.frontendservice.Service.CacheWriteCoordinator.Fence;
import org.example.frontendservice.config.AppConfig;
import org.example.frontendservice.config.InternalServiceAuth;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.JsonNode;

@Component
final class CacheSessionBootstrap {
    private static final Logger log = LoggerFactory.getLogger(CacheSessionBootstrap.class);
    private static final long RECOVERY_AGE = Duration.ofSeconds(30).toNanos();
    private static final int MAX_ATTEMPTS = 3;

    private final CacheWriteCoordinator coordinator;
    private final URI endpoint;
    private final RestTemplate client;
    private UUID bootEpoch;
    private int attempts;

    CacheSessionBootstrap(CacheWriteCoordinator coordinator,
                          @Value("${catalog.coordinator-base-url:}") String catalogOrigin,
                          @Value("${HTTP_CONNECT_TIMEOUT_MS:500}") long connectMillis,
                          @Value("${HTTP_INTERNAL_TIMEOUT_MS:1500}") long readMillis,
                          InternalServiceAuth authentication) {
        this.coordinator = coordinator;
        if (connectMillis <= 0 || readMillis <= 0) {
            throw new IllegalArgumentException("Catalog session HTTP timeouts must be positive");
        }
        endpoint = coordinator.enabled() ? sessionEndpoint(catalogOrigin) : null;
        client = AppConfig.backendClient(Duration.ofMillis(connectMillis), Duration.ofMillis(readMillis));
        client.getInterceptors().add((request, body, execution) -> {
            authentication.authenticate(request.getHeaders());
            return execution.execute(request, body);
        });
    }

    @Scheduled(fixedDelay = 2000)
    void refresh() {
        if (!coordinator.enabled() || !coordinator.bootstrapNeeded(RECOVERY_AGE) || attempts >= MAX_ATTEMPTS) {
            return;
        }
        if (bootEpoch == null) {
            bootEpoch = UUID.randomUUID();
        }
        attempts++;
        try {
            JsonNode current = client.getForObject(endpoint, JsonNode.class);
            if (current == null || (!current.path("epoch").isNull() && !current.path("epoch").isTextual())) {
                throw new IllegalArgumentException("Catalog session response has no valid epoch");
            }
            UUID expected = current.path("epoch").isNull() ? null : UUID.fromString(current.path("epoch").stringValue());
            Snapshot snapshot = client.postForObject(endpoint, new Registration(expected, bootEpoch), Snapshot.class);
            if (snapshot == null || !bootEpoch.equals(snapshot.epoch()) || snapshot.pending() == null) {
                throw new IllegalArgumentException("Catalog did not confirm a matching pending snapshot");
            }
            List<Fence> pending = snapshot.pending().stream().map(Pending::toFence).toList();
            coordinator.install(bootEpoch, pending);
            bootEpoch = null;
            attempts = 0;
        } catch (RestClientException | IllegalArgumentException | NullPointerException ex) {
            log.warn("Catalog cache session bootstrap failed attempt={} operatorActionRequired={}",
                    attempts, attempts == MAX_ATTEMPTS);
        }
    }

    private static URI sessionEndpoint(String origin) {
        URI uri;
        try {
            uri = URI.create(origin.strip());
        } catch (IllegalArgumentException ex) {
            throw new IllegalArgumentException("catalog.coordinator-base-url must be an HTTP(S) origin");
        }
        if (!("http".equalsIgnoreCase(uri.getScheme()) || "https".equalsIgnoreCase(uri.getScheme()))
                || uri.getHost() == null || uri.getUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null || !uri.getRawPath().matches("/*")
                || uri.getPort() == 0 || uri.getPort() > 65535 || uri.getRawAuthority().endsWith(":")) {
            throw new IllegalArgumentException("catalog.coordinator-base-url must be an HTTP(S) origin");
        }
        return uri.resolve("/internal/catalog/cache-session");
    }

    private record Registration(UUID expectedEpoch, UUID epoch) { }

    private record Snapshot(UUID epoch, List<Pending> pending) { }

    private record Pending(Integer id, UUID operationId, Long baseVersion) {
        Fence toFence() {
            if (id == null || operationId == null || baseVersion == null) {
                throw new IllegalArgumentException("Invalid pending fence");
            }
            return new Fence(id, operationId, baseVersion);
        }
    }
}
