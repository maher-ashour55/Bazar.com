package dos.project.Client;

import dos.project.Model.ReplicatedOrder;
import dos.project.config.OrderReplicaSettings;
import dos.project.config.InternalServiceAuth;
import java.net.SocketTimeoutException;
import java.net.http.HttpClient;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.UUID;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public final class OrderReplicaClient {
    public static final String KEY = "Idempotency-Key";
    public static final String FORWARDED = "X-Order-Forwarded";
    public record Ack(UUID operationId, String state) { }

    private final OrderReplicaSettings settings;
    private final RestClient forwardClient;
    private final RestClient replicationClient;

    public OrderReplicaClient(OrderReplicaSettings settings, InternalServiceAuth authentication) {
        this.settings = settings;
        forwardClient = client(settings.connectTimeout(), settings.forwardTimeout(), authentication);
        replicationClient = client(settings.connectTimeout(), settings.replicationTimeout(), authentication);
    }

    public ResponseEntity<byte[]> forward(int id, UUID operationId) {
        return forwardClient.post().uri(settings.coordinatorUrl().resolve("/api/order/purchase/" + id))
                .header(KEY, operationId.toString()).header(FORWARDED, "true")
                .accept(MediaType.APPLICATION_JSON)
                .exchange((request, response) -> {
                    MediaType contentType = response.getHeaders().getContentType();
                    return ResponseEntity.status(response.getStatusCode())
                            .contentType(contentType == null ? MediaType.APPLICATION_JSON : contentType)
                            .body(response.getBody().readAllBytes());
                });
    }

    public void replicate(UUID operationId, ReplicatedOrder order) {
        var response = replicationClient.put().uri(settings.peerUrl().resolve("/internal/order/operations/" + operationId))
                .header(KEY, operationId.toString()).contentType(MediaType.APPLICATION_JSON)
                .body(order).retrieve().toEntity(Ack.class);
        Ack ack = response.getBody();
        if (response.getStatusCode() != HttpStatus.OK || ack == null
                || !operationId.equals(ack.operationId()) || !"APPLIED".equals(ack.state())) {
            throw new RestClientException("Invalid Order replication acknowledgement");
        }
    }

    public boolean coordinatorReady() {
        try {
            return replicationClient.get().uri(settings.coordinatorUrl().resolve("/internal/health/ready"))
                    .header(FORWARDED, "true").retrieve().toBodilessEntity().getStatusCode() == HttpStatus.OK;
        } catch (RestClientException ex) {
            return false;
        }
    }

    public boolean writeDependencyAvailable() {
        var origin = settings.coordinator() ? settings.peerUrl() : settings.coordinatorUrl();
        String probe = settings.coordinator() ? "ready" : "write-availability";
        try {
            var request = replicationClient.get().uri(origin.resolve("/internal/health/" + probe));
            if (!settings.coordinator()) {
                request.header(FORWARDED, "true");
            }
            return request.retrieve().toBodilessEntity().getStatusCode() == HttpStatus.OK;
        } catch (RestClientException ex) {
            return false;
        }
    }

    public static HttpStatus unavailable(RestClientException failure) {
        Throwable cause = NestedExceptionUtils.getMostSpecificCause(failure);
        return failure instanceof ResourceAccessException
                && (cause instanceof HttpTimeoutException || cause instanceof SocketTimeoutException)
                ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE;
    }

    private static RestClient client(Duration connect, Duration read, InternalServiceAuth authentication) {
        HttpClient http = HttpClient.newBuilder().connectTimeout(connect).build();
        var factory = new JdkClientHttpRequestFactory(http);
        factory.setReadTimeout(read);
        return RestClient.builder().requestFactory(factory).defaultHeaders(authentication::authenticate).build();
    }
}
