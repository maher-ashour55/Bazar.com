package dos.catalogserver.Service;

import java.net.URI;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;

import dos.catalogserver.Exception.CatalogFailure;
import dos.catalogserver.Model.CatalogProtocol.Ack;
import dos.catalogserver.Model.CatalogProtocol.Apply;
import dos.catalogserver.Model.CatalogProtocol.CacheAck;
import dos.catalogserver.Model.CatalogProtocol.Completion;
import dos.catalogserver.Model.CatalogProtocol.Fence;
import dos.catalogserver.Model.CatalogProtocol.Invalidation;
import dos.catalogserver.Model.CatalogProtocol.Mutation;
import dos.catalogserver.config.CatalogSettings;
import dos.catalogserver.config.InternalServiceAuth;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import tools.jackson.databind.JsonNode;

import static dos.catalogserver.Model.CatalogProtocol.*;

@Component
class CatalogPeer {
    private final CatalogSettings settings;
    private final RestClient internal;
    private final RestClient forward;

    CatalogPeer(CatalogSettings settings, InternalServiceAuth authentication) {
        this.settings = settings;
        var http = HttpClient.newBuilder().connectTimeout(settings.connectTimeout()).build();
        internal = client(http, settings.internalTimeout(), authentication);
        forward = client(http, settings.forwardTimeout(), authentication);
    }

    void replicate(UUID key, Apply snapshot) {
        URI url = settings.peer().resolve("/internal/catalog/operations/" + key);
        var result = internal.put().uri(url).header(KEY, key.toString()).contentType(MediaType.APPLICATION_JSON)
                .body(snapshot).retrieve().toEntity(Ack.class);
        if (result.getStatusCode().value() != 200 || result.getBody() == null
                || !new Ack(key, "APPLIED").equals(result.getBody())) {
            throw new RestClientException("Invalid Catalog replica acknowledgement");
        }
    }

    void invalidate(Fence fence, UUID epoch) {
        var notice = new Invalidation(fence.operationId(), epoch, fence.baseVersion());
        notifyFrontend("invalidate", fence.id(), notice, new CacheAck(fence.operationId(), epoch, "FENCED"));
    }

    void complete(int id, UUID key, UUID epoch, boolean aborted, long version) {
        var notice = new Completion(key, epoch, aborted ? "ABORTED" : "COMMITTED", version);
        notifyFrontend("complete", id, notice, new CacheAck(key, epoch, "RELEASED"));
    }

    private void notifyFrontend(String action, int id, Object notice, CacheAck expected) {
        URI url = settings.frontend().resolve("/internal/cache/" + action + "/" + id);
        var response = internal.post().uri(url).header(KEY, expected.operationId().toString())
                .contentType(MediaType.APPLICATION_JSON).body(notice).retrieve().toEntity(CacheAck.class);
        if (response.getStatusCode().value() != 200 || !expected.equals(response.getBody())) {
            throw new RestClientException("Invalid Frontend acknowledgement for " + action);
        }
    }

    long settledVersion(int id) {
        URI url = settings.coordinator().resolve("/internal/catalog/books/" + id + "/read-state");
        try {
            var response = internal.get().uri(url).retrieve().toEntity(JsonNode.class);
            var body = response.getBody();
            if (response.getStatusCode().value() == 200 && body != null) {
                var version = body.path("version");
                if (version.isIntegralNumber() && version.canConvertToLong() && version.longValue() >= 0) {
                    return version.longValue();
                }
            }
        } catch (RestClientException ex) {
            if (timedOut(ex)) {
                throw new CatalogFailure(HttpStatus.GATEWAY_TIMEOUT,
                        "CATALOG_TIMEOUT", "Coordinator read-state timed out", null);
            }
            throw CatalogFailure.unavailable("Coordinator could not confirm the book version");
        }
        throw CatalogFailure.unavailable("Invalid coordinator read state");
    }

    boolean ready(URI origin) {
        return healthy(origin, "ready");
    }

    boolean writeAvailable(URI origin) {
        return healthy(origin, "write-availability");
    }

    private boolean healthy(URI origin, String probe) {
        if (origin == null) {
            return true;
        }
        try {
            return internal.get().uri(origin.resolve("/internal/health/" + probe))
                    .retrieve().toBodilessEntity().getStatusCode().value() == 200;
        } catch (RestClientException ex) {
            return false;
        }
    }

    ResponseEntity<byte[]> forward(Mutation mutation) {
        boolean decrement = mutation.update() == null;
        URI url = settings.coordinator().resolve("/api/catalog/" + (decrement ? "decrement/" : "update/")
                + mutation.bookId());
        try {
            var request = forward.method(decrement ? HttpMethod.POST : HttpMethod.PUT).uri(url)
                    .header(KEY, mutation.key().toString()).header(FORWARDED, "true");
            if (!decrement) {
                request.contentType(MediaType.APPLICATION_JSON).body(mutation.update());
            }
            return request.exchange((sent, response) -> {
                var result = ResponseEntity.status(response.getStatusCode()).header(KEY, mutation.key().toString());
                var headers = response.getHeaders();
                if (headers.getContentType() != null) {
                    result.contentType(headers.getContentType());
                }
                if (headers.getFirst(VERSION) != null) {
                    result.header(VERSION, headers.getFirst(VERSION));
                }
                return result.body(response.getBody().readAllBytes());
            });
        } catch (RestClientException ex) {
            throw CatalogFailure.pending(mutation.key(), timedOut(ex));
        }
    }

    static boolean timedOut(RestClientException ex) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(ex);
        return cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException;
    }

    private static RestClient client(HttpClient http, Duration timeout, InternalServiceAuth authentication) {
        var requests = new JdkClientHttpRequestFactory(http);
        requests.setReadTimeout(timeout);
        return RestClient.builder().requestFactory(requests).defaultHeaders(authentication::authenticate).build();
    }
}
