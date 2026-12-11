package dos.catalogserver.Service;

import dos.catalogserver.Exception.BookNotFoundException;
import dos.catalogserver.Exception.OutOfStockException;
import dos.catalogserver.Model.Book;
import dos.catalogserver.Model.BookInfoResult;
import dos.catalogserver.Model.BookSearchResult;
import dos.catalogserver.Model.UpdateRequest;
import dos.catalogserver.Repository.BookRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class CatalogService {
    private static final Logger log = LoggerFactory.getLogger(CatalogService.class);
    private final BookRepository books;
    private final String replicaId;

    public CatalogService(BookRepository books, @Value("${catalog.replica-id}") String replicaId) {
        this.books = books;
        this.replicaId = replicaId;
    }

    public List<BookSearchResult> findByTopic(String topic) {
        log.info("service=catalog replica={} action=search topic={}", replicaId, topic);
        var matches = books.findByTopic(topic);
        if (matches.isEmpty()) {
            throw new BookNotFoundException("No books found for topic: " + topic);
        }
        return matches.stream().map(book -> new BookSearchResult(book.getId(), book.getTitle())).toList();
    }

    public BookInfoResult findById(int id) {
        log.info("service=catalog replica={} action=info bookId={}", replicaId, id);
        return toInfoResult(requireBook(id));
    }

    @Transactional
    public BookInfoResult update(int id, UpdateRequest request) {
        log.info("service=catalog replica={} action=update bookId={} quantity={} price={}",
                replicaId, id, request.quantity(), request.price());
        if (books.update(id, request.quantity(), request.price()) == 0) {
            throw new BookNotFoundException("Book not found: " + id);
        }
        return toInfoResult(requireBook(id));
    }

    @Transactional
    public BookInfoResult decrementStock(int id) {
        if (books.decrementQuantity(id) == 0) {
            log.info("service=catalog replica={} action=decrement bookId={} outcome=rejected", replicaId, id);
            requireBook(id);
            throw new OutOfStockException();
        }
        log.info("service=catalog replica={} action=decrement bookId={} outcome=applied", replicaId, id);
        return toInfoResult(requireBook(id));
    }

    private Book requireBook(int id) {
        return books.findById(id).orElseThrow(() -> new BookNotFoundException("Book not found: " + id));
    }

    private BookInfoResult toInfoResult(Book book) {
        return new BookInfoResult(book.getTitle(), book.getQuantity(), book.getPrice());
    }
}
