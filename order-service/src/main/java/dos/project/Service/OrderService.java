
package dos.project.Service;

import dos.project.Client.BookNotFoundException;
import dos.project.Client.CatalogClient;
import dos.project.Client.CatalogServiceException;
import dos.project.Client.OutOfStockException;
import dos.project.Model.CatalogBookInfo;
import dos.project.Repository.OrderRepository;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Service;
import org.springframework.transaction.TransactionException;

import java.util.Map;
import java.util.concurrent.TimeUnit;

@Service
public class OrderService {

    private static final Logger log =
            LoggerFactory.getLogger(OrderService.class);

    private final CatalogClient catalogClient;
    private final OrderRepository orderRepository;

    public OrderService(
            CatalogClient catalogClient,
            OrderRepository orderRepository) {

        this.catalogClient = catalogClient;
        this.orderRepository = orderRepository;
    }

    public ResponseEntity<Map<String, String>> purchase(int id) {
        long start = System.nanoTime();
        if (id <= 0) {
            return reject(id, start, "validation", HttpStatus.BAD_REQUEST, "Book identifier must be positive");
        }

        CatalogBookInfo updated;
        String stage = "availability";

        try {
            CatalogBookInfo available = catalogClient.getInfo(id);
            if (available.getQuantity() == 0) {
                throw new OutOfStockException(id);
            }
            // The lookup is a precheck. Catalog's conditional SQL decides races for the last copy.
            stage = "decrement";
            updated = catalogClient.decrementStock(id);

        } catch (BookNotFoundException ex) {
            return reject(id, start, stage, HttpStatus.NOT_FOUND, ex.getMessage());

        } catch (OutOfStockException ex) {
            return reject(id, start, stage, HttpStatus.CONFLICT, ex.getMessage());

        } catch (CatalogServiceException ex) {
            return reject(id, start, stage, ex.getStatus(), ex.getMessage());
        }

        try {
            orderRepository.save(id, updated.getTitle());
        } catch (DataAccessException | TransactionException ex) {
            // Catalog has already committed; replaying the decrement here can consume another copy.
            return reject(id, start, "persistence", HttpStatus.INTERNAL_SERVER_ERROR, "Could not save order");
        }

        String message = "bought book " + updated.getTitle();

        log.info("{} service=order operation=purchase bookId={} status=200 availability=verified "
                + "decrement=applied persistence=saved durationMs={}", message, id, elapsedMs(start));

        return ResponseEntity.ok(Map.of("message", message));
    }

    private ResponseEntity<Map<String, String>> reject(int id, long start, String stage, HttpStatus status,
                                                       String message) {
        String summary = "service=order operation=purchase bookId={} stage={} status={} outcome={} durationMs={}";
        if (status == HttpStatus.INTERNAL_SERVER_ERROR || status == HttpStatus.BAD_GATEWAY) {
            log.error(summary, id, stage, status.value(), message, elapsedMs(start));
        } else {
            log.warn(summary, id, stage, status.value(), message, elapsedMs(start));
        }
        return ResponseEntity.status(status).body(Map.of("error", message));
    }

    private long elapsedMs(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }
}
