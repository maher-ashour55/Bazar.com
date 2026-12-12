package org.example.frontendservice.Controller;

import java.util.Map;
import java.util.UUID;

import org.example.frontendservice.Service.CacheWriteCoordinator;
import org.example.frontendservice.Service.CacheWriteCoordinator.Completion;
import org.example.frontendservice.Service.CacheWriteCoordinator.Fence;
import org.example.frontendservice.Service.CacheWriteCoordinator.Outcome;
import org.example.frontendservice.Service.CacheWriteCoordinator.Result;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/internal")
public class CacheNotificationController {
    private final CacheWriteCoordinator coordinator;

    public CacheNotificationController(CacheWriteCoordinator coordinator) {
        this.coordinator = coordinator;
    }

    @GetMapping(path = "/health/live", produces = "application/json")
    public Map<String, String> liveness() {
        return Map.of("status", "UP", "service", "frontend-service");
    }

    @GetMapping(path = "/health/ready", produces = "application/json")
    public ResponseEntity<?> readiness() {
        boolean ready = coordinator.ready();
        return ResponseEntity.status(ready ? HttpStatus.OK : HttpStatus.SERVICE_UNAVAILABLE)
                .body(Map.of("status", ready ? "UP" : "DOWN", "service", "frontend-service"));
    }

    @PostMapping(path = "/cache/invalidate/{id}", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?> invalidate(@PathVariable int id, @RequestHeader("Idempotency-Key") String key,
                                        @RequestBody JsonNode body) {
        Notice notice = notice(id, key, body);
        long version = version(body.path("baseVersion"));
        return acknowledge(coordinator.invalidate(notice.epoch(), new Fence(id, notice.operationId(), version)),
                notice, "FENCED");
    }

    @PostMapping(path = "/cache/complete/{id}", consumes = "application/json", produces = "application/json")
    public ResponseEntity<?> complete(@PathVariable int id, @RequestHeader("Idempotency-Key") String key,
                                      @RequestBody JsonNode body) {
        Notice notice = notice(id, key, body);
        String outcome = body.path("outcome").stringValue("");
        return acknowledge(coordinator.complete(notice.epoch(), id, notice.operationId(),
                new Completion(Outcome.valueOf(outcome), version(body.path("version")))), notice, "RELEASED");
    }

    private static Notice notice(int id, String key, JsonNode body) {
        if (id <= 0 || !body.isObject()) {
            throw new IllegalArgumentException();
        }
        UUID operationId = uuid(body.path("operationId").stringValue(""));
        if (!operationId.equals(uuid(key))) {
            throw new IllegalArgumentException();
        }
        return new Notice(operationId, uuid(body.path("epoch").stringValue("")));
    }

    private static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException();
        }
        return id;
    }

    private static long version(JsonNode value) {
        if (!value.isIntegralNumber() || !value.canConvertToLong() || value.longValue() < 0) {
            throw new IllegalArgumentException();
        }
        return value.longValue();
    }

    private static ResponseEntity<?> acknowledge(Result result, Notice notice, String state) {
        return switch (result) {
            case ACCEPTED -> ResponseEntity.ok(new Ack(notice.operationId(), notice.epoch(), state));
            case CONFLICT -> ResponseEntity.status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Notification conflicts with the active cache session"));
            case UNAVAILABLE -> ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("error", "Cache coordination is unavailable"));
        };
    }

    @ExceptionHandler({IllegalArgumentException.class, HttpMessageNotReadableException.class,
            MissingRequestHeaderException.class, MethodArgumentTypeMismatchException.class})
    public ResponseEntity<?> invalidNotification() {
        return ResponseEntity.badRequest().body(Map.of("error", "Invalid cache notification"));
    }

    public record Ack(UUID operationId, UUID epoch, String state) { }
    private record Notice(UUID operationId, UUID epoch) { }
}
