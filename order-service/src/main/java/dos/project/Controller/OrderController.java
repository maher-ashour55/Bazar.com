package dos.project.Controller;

import dos.project.Service.OrderService;
import dos.project.Service.ReplicatedOrderService;
import dos.project.Client.OrderReplicaClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/order")
public class OrderController {

    private static final Logger log = LoggerFactory.getLogger(OrderController.class);

    private final OrderService orderService;
    private final ReplicatedOrderService replicated;

    public OrderController(OrderService orderService, ReplicatedOrderService replicated) {
        this.orderService = orderService;
        this.replicated = replicated;
    }

    @PostMapping("/purchase/{id}")
    public ResponseEntity<?> purchase(@PathVariable int id,
                                      @RequestHeader(value = OrderReplicaClient.KEY, required = false) String key,
                                      @RequestHeader(value = OrderReplicaClient.FORWARDED, required = false) String forwarded) {
        UUID operation;
        try {
            operation = key == null ? UUID.randomUUID() : parseUuid(key);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(Map.of("error", "Idempotency-Key must be a UUID"));
        }
        ResponseEntity<?> response = replicated.enabled() && id > 0
                ? replicated.purchase(id, operation, forwarded != null)
                : orderService.purchase(id);
        return ResponseEntity.status(response.getStatusCode()).headers(response.getHeaders())
                .header(OrderReplicaClient.KEY, operation.toString()).body(response.getBody());
    }

    static UUID parseUuid(String value) {
        UUID uuid = UUID.fromString(value);
        if (!uuid.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("Expected a UUID");
        }
        return uuid;
    }

    @ExceptionHandler(MethodArgumentTypeMismatchException.class)
    public ResponseEntity<Map<String, String>> invalidIdentifier() {
        log.warn("service=order operation=purchase stage=validation status=400 outcome=invalid_identifier");
        return ResponseEntity.badRequest().body(Map.of("error", "Book identifier must be a positive integer"));
    }
}
