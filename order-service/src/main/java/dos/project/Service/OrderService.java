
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
        if (id <= 0) {
            return error(HttpStatus.BAD_REQUEST, "Book identifier must be positive");
        }

        CatalogBookInfo updated;

        try {
            CatalogBookInfo available = catalogClient.getInfo(id);
            if (available.getQuantity() == 0) {
                throw new OutOfStockException(id);
            }
            // The lookup is a precheck. Catalog's conditional SQL decides races for the last copy.
            updated = catalogClient.decrementStock(id);

        } catch (BookNotFoundException ex) {
            return error(HttpStatus.NOT_FOUND, ex.getMessage());

        } catch (OutOfStockException ex) {
            return error(HttpStatus.CONFLICT, ex.getMessage());

        } catch (CatalogServiceException ex) {
            return error(ex.getStatus(), ex.getMessage());
        }

        try {
            orderRepository.save(id, updated.getTitle());
        } catch (DataAccessException | TransactionException ex) {
            // Catalog has already committed; replaying the decrement here can consume another copy.
            return error(HttpStatus.INTERNAL_SERVER_ERROR, "Could not save order");
        }

        String message = "bought book " + updated.getTitle();

        log.info(message);

        return ResponseEntity.ok(Map.of("message", message));
    }

    private ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("error", message));
    }
}
