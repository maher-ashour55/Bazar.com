package dos.project.Controller;

import dos.project.Client.OrderReplicaClient;
import dos.project.Model.ReplicatedOrder;
import dos.project.Repository.OrderOperationRepository;
import dos.project.Service.ReplicatedOrderService;
import dos.project.config.OrderReplicaSettings;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.transaction.TransactionException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import tools.jackson.databind.JsonNode;

@RestController
public class OrderReplicationController {
    private final OrderReplicaSettings settings;
    private final OrderOperationRepository operations;
    private final ReplicatedOrderService service;

    public OrderReplicationController(OrderReplicaSettings settings, OrderOperationRepository operations,
                                      ReplicatedOrderService service) {
        this.settings = settings;
        this.operations = operations;
        this.service = service;
    }

    @GetMapping("/internal/health/live")
    public Map<String, String> live() {
        return Map.of("status", "UP", "service", settings.id());
    }

    @GetMapping("/internal/health/ready")
    public ResponseEntity<Map<String, String>> ready(
            @RequestHeader(value = OrderReplicaClient.FORWARDED, required = false) String forwarded) {
        boolean ready = service.ready(forwarded != null);
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ready ? "UP" : "DOWN", "service", settings.id()));
    }

    @GetMapping("/internal/health/write-availability")
    public ResponseEntity<Map<String, String>> writeAvailability(
            @RequestHeader(value = OrderReplicaClient.FORWARDED, required = false) String forwarded) {
        boolean available = service.writeAvailable(forwarded != null);
        return ResponseEntity.status(available ? 200 : 503)
                .body(Map.of("status", available ? "UP" : "DOWN", "service", settings.id()));
    }

    @PutMapping(path = "/internal/order/operations/{operationId}", consumes = "application/json",
            produces = "application/json")
    public ResponseEntity<?> apply(@PathVariable String operationId, @RequestHeader(OrderReplicaClient.KEY) String key,
                                   @RequestBody JsonNode body) {
        var operation = OrderController.parseUuid(operationId);
        if (!operation.equals(OrderController.parseUuid(key)) || !body.isObject()) {
            return badPayload();
        }
        JsonNode book = body.path("bookId");
        if (!book.isIntegralNumber() || !book.canConvertToInt()) {
            return badPayload();
        }
        var order = new ReplicatedOrder(OrderController.parseUuid(body.path("orderId").stringValue("")),
                book.intValue(), body.path("title").stringValue(null),
                Instant.parse(body.path("purchasedAt").stringValue("")));
        if (!order.valid()) {
            return badPayload();
        }
        if (!settings.enabled() || settings.coordinator()) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "Order apply is unavailable on this replica");
        }
        try {
            if (!operations.apply(operation, order)) {
                return error(HttpStatus.CONFLICT, "Replicated record conflicts with a stored operation");
            }
            return ResponseEntity.ok(new OrderReplicaClient.Ack(operation, "APPLIED"));
        } catch (DataAccessException | TransactionException ex) {
            return error(HttpStatus.SERVICE_UNAVAILABLE, "Peer persistence not confirmed");
        }
    }

    @ExceptionHandler({IllegalArgumentException.class, DateTimeParseException.class,
            HttpMessageNotReadableException.class, MissingRequestHeaderException.class})
    public ResponseEntity<?> badPayload() {
        return error(HttpStatus.BAD_REQUEST, "Invalid Order replication payload");
    }

    private static ResponseEntity<?> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).contentType(MediaType.APPLICATION_JSON).body(Map.of("error", message));
    }
}
