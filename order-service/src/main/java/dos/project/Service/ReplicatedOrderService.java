package dos.project.Service;

import dos.project.Client.BookNotFoundException;
import dos.project.Client.CatalogClient;
import dos.project.Client.CatalogServiceException;
import dos.project.Client.OrderReplicaClient;
import dos.project.Client.OutOfStockException;
import dos.project.Model.ReplicatedOrder;
import dos.project.Repository.OrderOperationRepository;
import dos.project.Repository.OrderOperationRepository.Operation;
import dos.project.config.OrderReplicaSettings;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;
import org.springframework.web.client.RestClientException;

@Service
public class ReplicatedOrderService {
    private static final Logger log = LoggerFactory.getLogger(ReplicatedOrderService.class);

    private final OrderReplicaSettings settings;
    private final CatalogClient catalog;
    private final OrderReplicaClient replicas;
    private final OrderOperationRepository operations;
    private final Map<UUID, Integer> active = new ConcurrentHashMap<>();

    public ReplicatedOrderService(OrderReplicaSettings settings, CatalogClient catalog, OrderReplicaClient replicas,
                                  OrderOperationRepository operations) {
        this.settings = settings;
        this.catalog = catalog;
        this.replicas = replicas;
        this.operations = operations;
    }

    public boolean enabled() {
        return settings.enabled();
    }

    public ResponseEntity<?> purchase(int id, UUID key, boolean forwarded) {
        if (!settings.coordinator()) {
            if (forwarded) {
                return error(HttpStatus.SERVICE_UNAVAILABLE, "Order coordinator unavailable");
            }
            try {
                log.info("service=order replica={} operationId={} stage=forward", settings.id(), key);
                return replicas.forward(id, key);
            } catch (RestClientException ex) {
                return pending(key, OrderReplicaClient.unavailable(ex), "Coordinator outcome not confirmed");
            }
        }
        return coordinate(id, key);
    }

    private ResponseEntity<?> coordinate(int id, UUID key) {
        Integer runningBook = active.putIfAbsent(key, id);
        if (runningBook != null) {
            return runningBook == id ? pending(key, HttpStatus.SERVICE_UNAVAILABLE, "Purchase is in progress")
                    : conflict();
        }
        try {
            return execute(id, key);
        } finally {
            active.remove(key);
        }
    }

    private ResponseEntity<?> execute(int id, UUID key) {
        try {
            boolean fresh = operations.reserve(key, id);
            Operation operation = operations.find(key);
            if (operation.order().bookId() != id) {
                return conflict();
            }
            if (!fresh) {
                return existing(operation);
            }
            ReplicatedOrder order = executeCatalog(operation);
            operations.saveLocal(key, order);
            return replicate(key, order);
        } catch (BookNotFoundException ex) {
            return reject(key, HttpStatus.NOT_FOUND, ex.getMessage());
        } catch (OutOfStockException ex) {
            return reject(key, HttpStatus.CONFLICT, ex.getMessage());
        } catch (CatalogServiceException ex) {
            return pending(key, ex.getStatus() == HttpStatus.GATEWAY_TIMEOUT ? HttpStatus.GATEWAY_TIMEOUT
                    : HttpStatus.SERVICE_UNAVAILABLE, "Catalog outcome not confirmed");
        } catch (DataAccessException | TransactionException ex) {
            return pending(key, HttpStatus.SERVICE_UNAVAILABLE, "Order persistence not confirmed");
        }
    }

    private ReplicatedOrder executeCatalog(Operation operation) {
        int bookId = operation.order().bookId();
        UUID key = operation.operationId();
        if (catalog.getInfoForPurchase(bookId).getQuantity() == 0) {
            throw new OutOfStockException(bookId);
        }
        operations.markSent(key);
        var updated = catalog.decrementStock(bookId, key);
        return new ReplicatedOrder(operation.order().orderId(), bookId, updated.getTitle(), Instant.now());
    }

    private ResponseEntity<?> replicate(UUID key, ReplicatedOrder order) {
        try {
            log.info("service=order replica={} operationId={} stage=replication", settings.id(), key);
            replicas.replicate(key, order);
            operations.acknowledge(key);
            log.info("service=order replica={} operationId={} stage=acknowledged bookId={}", settings.id(), key, order.bookId());
            return success(order);
        } catch (RestClientException ex) {
            return pending(key, OrderReplicaClient.unavailable(ex), "Peer persistence not confirmed");
        }
    }

    private ResponseEntity<?> existing(Operation operation) {
        return switch (operation.state()) {
            case SUCCEEDED -> success(operation.order());
            case REJECTED -> error(HttpStatus.valueOf(operation.errorStatus()), operation.error());
            default -> pending(operation.operationId(), HttpStatus.SERVICE_UNAVAILABLE, "Purchase outcome is pending");
        };
    }

    private ResponseEntity<?> reject(UUID key, HttpStatus status, String message) {
        try {
            operations.reject(key, status.value(), message);
            return error(status, message);
        } catch (DataAccessException | TransactionException ex) {
            return pending(key, HttpStatus.SERVICE_UNAVAILABLE, "Purchase outcome is pending");
        }
    }

    private static ResponseEntity<?> success(ReplicatedOrder order) {
        return ResponseEntity.ok(Map.of("message", "bought book " + order.title()));
    }

    private static ResponseEntity<?> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }

    private static ResponseEntity<?> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("error", "Operation key conflicts",
                "code", "KEY_CONFLICT"));
    }

    private ResponseEntity<?> pending(UUID key, HttpStatus status, String message) {
        log.warn("service=order replica={} operationId={} status={} outcome=pending", settings.id(), key, status.value());
        return ResponseEntity.status(status).body(Map.of("error", message, "code", "WRITE_PENDING",
                "operationId", key.toString()));
    }
}
