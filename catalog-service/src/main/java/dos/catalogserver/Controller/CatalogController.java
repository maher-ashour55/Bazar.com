
package dos.catalogserver.Controller;

import dos.catalogserver.Model.BookInfoResult;
import dos.catalogserver.Model.BookSearchResult;
import dos.catalogserver.Model.UpdateRequest;
import dos.catalogserver.Service.CatalogService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/catalog")
public class CatalogController {

    @Autowired
    private CatalogService service;

    @GetMapping("/search/{topic}")
    public List<BookSearchResult> search(@PathVariable String topic) {
        return service.findByTopic(topic);
    }

    @GetMapping("/info/{id}")
    public BookInfoResult info(@PathVariable int id) {
        return service.findById(id);
    }

    @PutMapping("/update/{id}")
    public BookInfoResult update(
            @PathVariable int id,
            @RequestBody UpdateRequest request) {
        return service.update(id, request);
    }

    // Atomically decrement stock by one.
    @PostMapping("/decrement/{id}")
    public ResponseEntity<?> decrement(@PathVariable int id) {

        BookInfoResult result = service.decrementStock(id);

        if (result == null) {
            return ResponseEntity
                    .status(HttpStatus.CONFLICT)
                    .body(Map.of("error", "Item out of stock"));
        }

        return ResponseEntity.ok(result);
    }
}
