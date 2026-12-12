
package org.example.frontendservice.Service;

import org.example.frontendservice.config.BackendReplicas;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.util.UriUtils;

import java.net.SocketTimeoutException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import tools.jackson.databind.JsonNode;

@Service
public class FrontendService {

    private static final Logger log = LoggerFactory.getLogger(FrontendService.class);

    private final RestTemplate restTemplate;
    private final RestTemplate purchaseRestTemplate;

    private final RoundRobinSelector catalog;
    private final RoundRobinSelector order;
    private final BookInfoCache cache;
    private final CacheWriteCoordinator coordinator;
    private final boolean cacheEnabled;

    public FrontendService(RestTemplate restTemplate, BackendReplicas replicas, BookInfoCache cache,
                           CacheWriteCoordinator coordinator, boolean cacheEnabled) {
        this(restTemplate, restTemplate, replicas, cache, coordinator, cacheEnabled);
    }

    @Autowired
    public FrontendService(@Qualifier("restTemplate") RestTemplate restTemplate,
                           @Qualifier("purchaseRestTemplate") RestTemplate purchaseRestTemplate,
                           BackendReplicas replicas, BookInfoCache cache, CacheWriteCoordinator coordinator,
                           @Value("${cache.enabled:false}") boolean cacheEnabled) {
        this.restTemplate = restTemplate;
        this.purchaseRestTemplate = purchaseRestTemplate;
        this.catalog = new RoundRobinSelector(replicas.catalog());
        this.order = new RoundRobinSelector(replicas.order());
        this.cache = cache;
        this.coordinator = coordinator;
        this.cacheEnabled = cacheEnabled;
    }

    public ResponseEntity<?> search(String topic) {
        return forward("search", "catalog", HttpMethod.GET, catalog.next(),
                UriUtils.encodePathSegment(topic, StandardCharsets.UTF_8));
    }

    public ResponseEntity<?> info(int id) {
        if (id <= 0) {
            return invalidIdentifier("info");
        }
        CacheWriteCoordinator.ReadAttempt attempt = null;
        if (coordinator.enabled()) {
            attempt = coordinator.beginRead(id, cacheEnabled);
            if (attempt == null) {
                cache.metrics().coordinationRejections.increment();
                return error(HttpStatus.SERVICE_UNAVAILABLE, "Book information is temporarily unavailable");
            }
        }
        if (cacheEnabled) {
            ResponseEntity<?> cached = attempt == null ? cache.get(id) : attempt.hit();
            if (cached != null) {
                cache.metrics().hits.increment();
                log.debug("service=frontend cache=hit bookId={}", id);
                return cached;
            }
            log.debug("service=frontend cache=miss bookId={}", id);
            cache.metrics().misses.increment();
        } else {
            cache.metrics().disabledBypasses.increment();
        }

        ResponseEntity<?> response = lookupBook(id);
        if (attempt != null && !coordinator.finishRead(attempt, response, cacheEnabled)) {
            cache.metrics().staleResponses.increment();
            return error(HttpStatus.SERVICE_UNAVAILABLE, "Book information changed during lookup");
        }
        if (cacheEnabled && attempt == null) {
            cache.store(id, response);
        }
        return response;
    }

    private ResponseEntity<?> lookupBook(int id) {
        cache.metrics().backendRequests.increment();
        long started = System.nanoTime();
        try {
            return forward("info", "catalog", HttpMethod.GET, catalog.next(), Integer.toString(id));
        } finally {
            cache.metrics().backendNanos.add(System.nanoTime() - started);
        }
    }

    public ResponseEntity<?> purchase(int id) {
        return purchase(id, null);
    }

    public ResponseEntity<?> purchase(int id, String key) {
        if (id <= 0) {
            return invalidIdentifier("purchase");
        }
        UUID operation;
        try {
            operation = key == null ? UUID.randomUUID() : UUID.fromString(key);
            if (key != null && !operation.toString().equalsIgnoreCase(key)) {
                return error(HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUID");
            }
        } catch (IllegalArgumentException ex) {
            return error(HttpStatus.BAD_REQUEST, "Idempotency-Key must be a UUID");
        }
        ResponseEntity<?> response = forward("purchase", "order", HttpMethod.POST, order.next(),
                Integer.toString(id), operation);
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .header("Idempotency-Key", operation.toString()).body(response.getBody());
    }

    private ResponseEntity<?> forward(String operation, String backend, HttpMethod method, URI base, String argument) {
        return forward(operation, backend, method, base, argument, null);
    }

    private ResponseEntity<?> forward(String operation, String backend, HttpMethod method, URI base,
                                      String argument, UUID purchaseKey) {
        long start = System.nanoTime();
        ResponseEntity<?> result;
        String outcome;
        try {
            URI endpoint = URI.create(base.toASCIIString() + "/" + operation + "/" + argument);
            HttpHeaders headers = new HttpHeaders();
            if (purchaseKey != null) {
                headers.set("Idempotency-Key", purchaseKey.toString());
            }
            RestTemplate client = purchaseKey == null ? restTemplate : purchaseRestTemplate;
            var response = client.exchange(endpoint, method, new HttpEntity<>(headers), byte[].class);
            MediaType type = response.getHeaders().getContentType();
            result = ResponseEntity.status(response.getStatusCode())
                    .contentType(type == null ? MediaType.APPLICATION_JSON : type)
                    .body(response.getBody());
            outcome = "response";
        } catch (RestClientResponseException ex) {
            HttpStatusCode status = ex.getStatusCode();
            MediaType type = ex.getResponseHeaders() == null ? null : ex.getResponseHeaders().getContentType();
            byte[] body = ex.getResponseBodyAsByteArray();
            if (status.is4xxClientError() && type != null && body.length > 0
                    && (MediaType.APPLICATION_JSON.includes(type)
                    || new MediaType("application", "*+json").includes(type))) {
                result = ResponseEntity.status(status).contentType(type).body(body);
            } else if (purchaseKey != null && (status.value() == 503 || status.value() == 504)
                    && isPendingPurchase(ex, purchaseKey)) {
                result = ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "Purchase outcome is pending", "code", "WRITE_PENDING",
                                "operationId", purchaseKey.toString()));
            } else {
                // Keep upstream status codes while withholding upstream diagnostics and non-JSON errors.
                result = error(status, "Backend rejected or could not process the request");
            }
            outcome = "backend_status";
        } catch (ResourceAccessException ex) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(ex);
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                result = error(HttpStatus.GATEWAY_TIMEOUT, "Backend request timed out");
                outcome = "timeout";
            } else {
                result = error(HttpStatus.SERVICE_UNAVAILABLE, "Backend service unavailable");
                outcome = "unavailable";
            }
        } catch (RestClientException ex) {
            result = error(HttpStatus.BAD_GATEWAY, "Invalid backend response");
            outcome = "invalid_response";
        }
        HttpStatusCode status = result.getStatusCode();
        long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
        String replica = base.getPort() == -1 ? base.getHost() : base.getHost() + ":" + base.getPort();
        String summary = "service=frontend operation={} backend={} method={} status={} outcome={} durationMs={} replica={}";
        if (status.is2xxSuccessful()) {
            log.info(summary, operation, backend, method, status.value(), outcome, elapsedMs, replica);
        } else if (status.is5xxServerError() && status.value() != 503 && status.value() != 504) {
            log.error(summary, operation, backend, method, status.value(), outcome, elapsedMs, replica);
        } else {
            log.warn(summary, operation, backend, method, status.value(), outcome, elapsedMs, replica);
        }
        return result;
    }

    private static boolean isPendingPurchase(RestClientResponseException failure, UUID operation) {
        try {
            JsonNode body = failure.getResponseBodyAs(JsonNode.class);
            return body != null && "WRITE_PENDING".equals(body.path("code").stringValue(""))
                    && operation.toString().equals(body.path("operationId").stringValue(""));
        } catch (RestClientException | IllegalStateException ex) {
            return false;
        }
    }

    private ResponseEntity<Map<String, String>> invalidIdentifier(String operation) {
        log.warn("service=frontend operation={} status=400 outcome=invalid_identifier", operation);
        return error(HttpStatus.BAD_REQUEST, "Book identifier must be positive");
    }

    private ResponseEntity<Map<String, String>> error(HttpStatusCode status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", message));
    }
}
