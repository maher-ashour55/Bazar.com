package dos.catalogserver.Controller;

import java.util.Map;

import dos.catalogserver.Model.CatalogProtocol.Ack;
import dos.catalogserver.Model.CatalogProtocol.Apply;
import dos.catalogserver.Model.CatalogProtocol.CacheSession;
import dos.catalogserver.Model.CatalogProtocol.Epoch;
import dos.catalogserver.Model.CatalogProtocol.ReadState;
import dos.catalogserver.Model.CatalogProtocol.Registration;
import dos.catalogserver.Service.CatalogWrites;
import dos.catalogserver.config.CatalogSettings;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.dao.DataAccessException;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import static dos.catalogserver.Model.CatalogProtocol.*;

@RestController
@RequestMapping("/internal")
public class CatalogInternalController {
    private final CatalogWrites writes;
    private final CatalogSettings settings;
    private final JdbcTemplate db;

    public CatalogInternalController(CatalogWrites writes, CatalogSettings settings, JdbcTemplate db) {
        this.writes = writes;
        this.settings = settings;
        this.db = db;
    }

    @GetMapping("/health/ready")
    public ResponseEntity<Map<String, String>> ready() {
        return health(false);
    }

    @GetMapping("/health/live")
    public Map<String, String> live() {
        return Map.of("status", "UP", "service", settings.id());
    }

    @GetMapping("/health/write-availability")
    public ResponseEntity<Map<String, String>> writeAvailability() {
        return health(true);
    }

    private ResponseEntity<Map<String, String>> health(boolean checkWrite) {
        boolean up;
        try {
            db.queryForObject("""
                    SELECT (SELECT COUNT(*) FROM (SELECT 1 FROM books LIMIT 1))
                         + (SELECT COUNT(*) FROM (SELECT 1 FROM catalog_writes LIMIT 1))
                         + (SELECT COUNT(*) FROM (SELECT 1 FROM catalog_applies LIMIT 1))
                         + (SELECT COUNT(*) FROM (SELECT 1 FROM catalog_versions LIMIT 1))
                         + (SELECT COUNT(*) FROM (SELECT 1 FROM catalog_cache_session LIMIT 1))
                    """, Long.class);
            up = checkWrite ? writes.writeAvailable() : writes.coordinatorReady();
        } catch (DataAccessException ex) {
            up = false;
        }
        return ResponseEntity.status(up ? 200 : 503)
                .body(Map.of("status", up ? "UP" : "DOWN", "service", settings.id()));
    }

    @GetMapping("/catalog/books/{id}/read-state")
    public ReadState readState(@PathVariable int id) {
        return writes.readState(id);
    }

    @GetMapping("/catalog/cache-session")
    public Epoch epoch() {
        return writes.epoch();
    }

    @PostMapping("/catalog/cache-session")
    public CacheSession register(@RequestBody JsonNode body) {
        return writes.register(Registration.from(body));
    }

    @PutMapping("/catalog/operations/{operationId}")
    public Ack apply(@PathVariable String operationId, @RequestHeader(KEY) String key, @RequestBody JsonNode body) {
        var operation = uuid(operationId);
        if (!operation.equals(uuid(key))) {
            throw new IllegalArgumentException("Idempotency-Key must match the replica operation ID");
        }
        return writes.apply(operation, Apply.from(body));
    }
}
