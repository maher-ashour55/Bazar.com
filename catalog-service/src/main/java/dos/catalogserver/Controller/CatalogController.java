package dos.catalogserver.Controller;

import dos.catalogserver.Model.BookSearchResult;
import dos.catalogserver.Model.CatalogProtocol.Mutation;
import dos.catalogserver.Model.UpdateRequest;
import dos.catalogserver.Service.CatalogService;
import dos.catalogserver.Service.CatalogWrites;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.UUID;

import static dos.catalogserver.Model.CatalogProtocol.*;

@RestController
@RequestMapping("/api/catalog")
public class CatalogController {
    private final CatalogService service;
    private final CatalogWrites writes;

    public CatalogController(CatalogService service, CatalogWrites writes) {
        this.service = service;
        this.writes = writes;
    }

    @GetMapping("/search/{topic}")
    public List<BookSearchResult> search(@PathVariable String topic) {
        return service.findByTopic(topic);
    }

    @GetMapping("/info/{id}")
    public ResponseEntity<?> info(@PathVariable int id) {
        return writes.info(id);
    }

    @PutMapping("/update/{id}")
    public ResponseEntity<?> update(@PathVariable int id, @RequestBody JsonNode request,
                                    @RequestHeader(name = KEY, required = false) String key,
                                    @RequestHeader(name = FORWARDED, required = false) String forwarded) {
        return writes.write(new Mutation(operation(key), id, UpdateRequest.from(request)), forwarded != null);
    }

    @PostMapping("/decrement/{id}")
    public ResponseEntity<?> decrement(@PathVariable int id,
                                       @RequestHeader(name = KEY, required = false) String key,
                                       @RequestHeader(name = FORWARDED, required = false) String forwarded) {
        return writes.write(new Mutation(operation(key), id, null), forwarded != null);
    }

    private static UUID operation(String key) {
        return key == null ? UUID.randomUUID() : uuid(key);
    }
}
