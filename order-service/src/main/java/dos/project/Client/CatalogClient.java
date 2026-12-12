package dos.project.Client;

import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;

import dos.project.Model.CatalogBookInfo;
import dos.project.config.OrderReplicaSettings;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;
import tools.jackson.databind.JsonNode;

@Component
public class CatalogClient {
    private final RestClient restClient;
    private final RestClient coordinator;
    private final RestClient coordinatorQuery;

    @Autowired
    public CatalogClient(
            @Value("${catalog.base-url}") String catalogBaseUrl,
            @Value("${catalog.connect-timeout:1s}") Duration connectTimeout,
            @Value("${catalog.read-timeout:2s}") Duration readTimeout,
            @Value("${catalog.coordinator-base-url:}") String coordinatorOrigin,
            @Value("${HTTP_CATALOG_WRITE_TIMEOUT_MS:15000}") long catalogWriteMillis) {
        HttpClient client = HttpClient.newBuilder().connectTimeout(connectTimeout).build();
        JdkClientHttpRequestFactory requests = new JdkClientHttpRequestFactory(client);
        requests.setReadTimeout(readTimeout);
        restClient = RestClient.builder().baseUrl(catalogBaseUrl).requestFactory(requests).build();
        if (catalogWriteMillis <= 0) {
            throw new IllegalArgumentException("HTTP_CATALOG_WRITE_TIMEOUT_MS must be positive");
        }
        String origin = coordinatorOrigin.isBlank() ? catalogBaseUrl
                : OrderReplicaSettings.origin(coordinatorOrigin, "catalog.coordinator-base-url").toString();
        coordinatorQuery = RestClient.builder().baseUrl(origin).requestFactory(requests).build();
        var replicatedRequests = new JdkClientHttpRequestFactory(client);
        replicatedRequests.setReadTimeout(Duration.ofMillis(catalogWriteMillis));
        coordinator = RestClient.builder().baseUrl(origin).requestFactory(replicatedRequests).build();
    }

    public CatalogClient(String catalogBaseUrl, Duration connectTimeout, Duration readTimeout) {
        this(catalogBaseUrl, connectTimeout, readTimeout, "", readTimeout.toMillis());
    }

    public CatalogBookInfo getInfo(int id) {
        return request(restClient, HttpMethod.GET, "/api/catalog/info/{id}", id, null);
    }

    public CatalogBookInfo decrementStock(int id) {
        return request(restClient, HttpMethod.POST, "/api/catalog/decrement/{id}", id, null);
    }

    public CatalogBookInfo getInfoForPurchase(int id) {
        return request(coordinatorQuery, HttpMethod.GET, "/api/catalog/info/{id}", id, null);
    }

    public boolean writeAvailable() {
        try {
            return coordinatorQuery.get().uri("/internal/health/write-availability")
                    .retrieve().toBodilessEntity().getStatusCode() == HttpStatus.OK;
        } catch (RestClientException ex) {
            return false;
        }
    }

    public CatalogBookInfo decrementStock(int id, UUID operationId) {
        return request(coordinator, HttpMethod.POST, "/api/catalog/decrement/{id}", id, operationId);
    }

    private CatalogBookInfo request(RestClient target, HttpMethod method, String path, int id, UUID operationId) {
        try {
            var request = target.method(method).uri(path, id);
            if (operationId != null) {
                request.header(OrderReplicaClient.KEY, operationId.toString());
            }
            var response = request.retrieve().toEntity(CatalogBookInfo.class);
            CatalogBookInfo book = response.getBody();
            if (response.getStatusCode() != HttpStatus.OK || book == null
                    || book.getTitle() == null || book.getTitle().isBlank()
                    || book.getQuantity() == null || book.getQuantity() < 0) {
                throw new CatalogServiceException(HttpStatus.BAD_GATEWAY, "Invalid Catalog response");
            }
            return book;
        } catch (RestClientResponseException ex) {
            int status = ex.getStatusCode().value();
            if (status == 404) {
                throw new BookNotFoundException(id);
            }
            if (status == 409 && method == HttpMethod.POST) {
                if (operationId != null && !isStockRejection(ex)) {
                    throw new CatalogServiceException(HttpStatus.SERVICE_UNAVAILABLE, "Catalog operation requires reconciliation");
                }
                throw new OutOfStockException(id);
            }
            if (status == 503) {
                throw new CatalogServiceException(HttpStatus.SERVICE_UNAVAILABLE, "Catalog service unavailable");
            }
            if (status == 504) {
                throw new CatalogServiceException(HttpStatus.GATEWAY_TIMEOUT, "Catalog request timed out");
            }
            throw new CatalogServiceException(HttpStatus.BAD_GATEWAY, "Catalog could not process the request");
        } catch (ResourceAccessException ex) {
            Throwable cause = NestedExceptionUtils.getMostSpecificCause(ex);
            if (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException) {
                throw new CatalogServiceException(HttpStatus.GATEWAY_TIMEOUT, "Catalog request timed out");
            }
            throw new CatalogServiceException(HttpStatus.SERVICE_UNAVAILABLE, "Catalog service unavailable");
        } catch (RestClientException ex) {
            throw new CatalogServiceException(HttpStatus.BAD_GATEWAY, "Invalid Catalog response");
        }
    }

    private static boolean isStockRejection(RestClientResponseException response) {
        try {
            JsonNode body = response.getResponseBodyAs(JsonNode.class);
            if (body == null) {
                return false;
            }
            String code = body.path("code").stringValue("");
            return "OUT_OF_STOCK".equals(code) || (code.isEmpty()
                    && body.path("error").stringValue("").toLowerCase(java.util.Locale.ROOT).contains("out of stock"));
        } catch (RestClientException | IllegalStateException ex) {
            return false;
        }
    }
}
