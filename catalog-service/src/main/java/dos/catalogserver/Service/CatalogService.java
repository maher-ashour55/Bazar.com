package dos.catalogserver.Service;

import dos.catalogserver.Exception.BookNotFoundException;
import dos.catalogserver.Model.BookSearchResult;
import dos.catalogserver.Repository.BookRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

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

}
