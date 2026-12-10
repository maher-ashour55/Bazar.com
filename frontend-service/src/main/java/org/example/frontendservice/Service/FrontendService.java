
package org.example.frontendservice.Service;

import org.springframework.beans.factory.annotation.Value;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import org.springframework.web.client.RestTemplate;

import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class FrontendService {

    private static final Logger log = LoggerFactory.getLogger(FrontendService.class);

    private final RestTemplate restTemplate;

    private final String catalogBaseUrl;
    private final String orderBaseUrl;

    public FrontendService(
            RestTemplate restTemplate,
            @Value("${catalog.base-url}") String catalogBaseUrl,
            @Value("${order.base-url}") String orderBaseUrl) {
        this.restTemplate = restTemplate;
        this.catalogBaseUrl = catalogBaseUrl;
        this.orderBaseUrl = orderBaseUrl;
    }

    public ResponseEntity<?> search(String topic) {
        return forward("search", "catalog", HttpMethod.GET, catalogBaseUrl + "/search/{topic}", topic);
    }

    public ResponseEntity<?> info(int id) {
        return id > 0 ? forward("info", "catalog", HttpMethod.GET, catalogBaseUrl + "/info/{id}", id)
                : invalidIdentifier("info");
    }

    public ResponseEntity<?> purchase(int id) {
        return id > 0 ? forward("purchase", "order", HttpMethod.POST, orderBaseUrl + "/purchase/{id}", id)
                : invalidIdentifier("purchase");
    }

    private ResponseEntity<?> forward(String operation, String backend, HttpMethod method, String url, Object argument) {
        long start = System.nanoTime();
        ResponseEntity<?> result;
        String outcome;
        try {
            var response = restTemplate.exchange(url, method, null, byte[].class, argument);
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
        String summary = "service=frontend operation={} backend={} method={} status={} outcome={} durationMs={}";
        if (status.is2xxSuccessful()) {
            log.info(summary, operation, backend, method, status.value(), outcome, elapsedMs);
        } else if (status.is5xxServerError() && status.value() != 503 && status.value() != 504) {
            log.error(summary, operation, backend, method, status.value(), outcome, elapsedMs);
        } else {
            log.warn(summary, operation, backend, method, status.value(), outcome, elapsedMs);
        }
        return result;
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
