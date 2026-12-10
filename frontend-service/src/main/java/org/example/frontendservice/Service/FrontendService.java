
package org.example.frontendservice.Service;

import org.springframework.beans.factory.annotation.Value;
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

@Service
public class FrontendService {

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
        return forward(HttpMethod.GET, catalogBaseUrl + "/search/{topic}", topic);
    }

    public ResponseEntity<?> info(int id) {
        return id > 0 ? forward(HttpMethod.GET, catalogBaseUrl + "/info/{id}", id)
                : error(HttpStatus.BAD_REQUEST, "Book identifier must be positive");
    }

    public ResponseEntity<?> purchase(int id) {
        return id > 0 ? forward(HttpMethod.POST, orderBaseUrl + "/purchase/{id}", id)
                : error(HttpStatus.BAD_REQUEST, "Book identifier must be positive");
    }

    private ResponseEntity<?> forward(HttpMethod method, String url, Object argument) {
        try {
            var response = restTemplate.exchange(url, method, null, byte[].class, argument);
            MediaType type = response.getHeaders().getContentType();
            return ResponseEntity.status(response.getStatusCode())
                    .contentType(type == null ? MediaType.APPLICATION_JSON : type)
                    .body(response.getBody());
        } catch (RestClientResponseException ex) {
            HttpStatusCode status = ex.getStatusCode();
            MediaType type = ex.getResponseHeaders() == null ? null : ex.getResponseHeaders().getContentType();
            byte[] body = ex.getResponseBodyAsByteArray();
            if (status.is4xxClientError() && type != null && body.length > 0
                    && (MediaType.APPLICATION_JSON.includes(type)
                    || new MediaType("application", "*+json").includes(type))) {
                return ResponseEntity.status(status).contentType(type).body(body);
            }
            // Keep upstream status codes while withholding upstream diagnostics and non-JSON errors.
            return error(status, "Backend rejected or could not process the request");
        } catch (ResourceAccessException ex) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(ex);
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                return error(HttpStatus.GATEWAY_TIMEOUT, "Backend request timed out");
            }
            return error(HttpStatus.SERVICE_UNAVAILABLE, "Backend service unavailable");
        } catch (RestClientException ex) {
            return error(HttpStatus.BAD_GATEWAY, "Invalid backend response");
        }
    }

    private ResponseEntity<Map<String, String>> error(HttpStatusCode status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", message));
    }
}
