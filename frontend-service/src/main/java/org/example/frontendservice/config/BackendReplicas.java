package org.example.frontendservice.config;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import org.springframework.core.env.Environment;

/** Immutable API base addresses, in the configured order for each service. */
public record BackendReplicas(List<URI> catalog, List<URI> order) {
    public BackendReplicas {
        catalog = List.copyOf(catalog);
        order = List.copyOf(order);
        if (catalog.isEmpty() || order.isEmpty()) {
            throw new IllegalArgumentException("Catalog and Order each require at least one backend");
        }
    }

    static BackendReplicas from(Environment environment) {
        return new BackendReplicas(
                resolve(environment, "catalog", "CATALOG_REPLICA_URLS", "/api/catalog"),
                resolve(environment, "order", "ORDER_REPLICA_URLS", "/api/order"));
    }

    private static List<URI> resolve(Environment environment, String group, String variable, String apiPath) {
        String property = group + ".replica-urls";
        String configured = environment.getProperty(property, environment.getProperty(variable));
        if (configured == null) {
            String legacy = group + ".base-url";
            return List.of(parseAddress(environment.getRequiredProperty(legacy), legacy, 1));
        }

        List<URI> addresses = new ArrayList<>();
        for (String entry : configured.split(",", -1)) {
            int position = addresses.size() + 1;
            URI origin = parseAddress(entry, property, position);
            if (!origin.getRawPath().isEmpty()) {
                throw invalid(property, position, "expected a base origin without an API path");
            }
            URI address = URI.create(origin + apiPath);
            if (addresses.contains(address)) {
                throw invalid(property, position, "duplicate replica URL");
            }
            addresses.add(address);
        }
        return addresses;
    }

    private static URI parseAddress(String value, String property, int position) {
        if (value.isBlank()) {
            throw invalid(property, position, "empty URL");
        }

        URI uri;
        try {
            uri = URI.create(value.strip());
        } catch (IllegalArgumentException ex) {
            throw invalid(property, position, "malformed URL");
        }
        String scheme = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        int port = uri.getPort();
        if ((!scheme.equals("http") && !scheme.equals("https")) || uri.getHost() == null
                || port == 0 || port > 65535 || uri.getRawAuthority().endsWith(":")
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw invalid(property, position, "expected an HTTP(S) URL with a valid host and port, without user info, query or fragment");
        }

        String authority = uri.getHost().toLowerCase(Locale.ROOT);
        if (port != -1 && port != (scheme.equals("https") ? 443 : 80)) {
            authority += ":" + port;
        }
        String path = uri.getRawPath().replaceAll("/+$", "");
        return URI.create(scheme + "://" + authority + path);
    }

    private static IllegalArgumentException invalid(String property, int position, String reason) {
        return new IllegalArgumentException(property + " entry " + position + ": " + reason);
    }
}
