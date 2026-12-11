package dos.catalogserver.Repository;

import java.util.List;
import java.util.UUID;

import dos.catalogserver.Exception.BookNotFoundException;
import dos.catalogserver.Exception.CatalogFailure;
import dos.catalogserver.Model.BookInfoResult;
import dos.catalogserver.Model.CatalogProtocol.Apply;
import dos.catalogserver.Model.CatalogProtocol.Fence;
import dos.catalogserver.Model.CatalogProtocol.Mutation;
import dos.catalogserver.Model.UpdateRequest;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class CatalogJournal {
    public enum Phase { APPLIED, REPLICATED, ABORTING, DONE, ABORTED }

    public record Entry(Mutation mutation, long baseVersion, long version, BookInfoResult book, Phase phase) {
        public Apply snapshot() {
            return new Apply(mutation.bookId(), baseVersion, version, book.getPrice(), book.getQuantity());
        }
    }

    public record BookState(BookInfoResult book, long version, boolean pending) { }

    private final JdbcTemplate db;
    private final BookRepository books;

    public CatalogJournal(JdbcTemplate db, BookRepository books) {
        this.db = db;
        this.books = books;
    }

    public BookState book(int id) {
        return db.query("""
                SELECT title, quantity, price, COALESCE(v.version, 0) AS version,
                       EXISTS(SELECT 1 FROM catalog_writes w WHERE w.book_id=b.id
                              AND w.phase NOT IN ('DONE', 'ABORTED')) AS pending
                FROM books b LEFT JOIN catalog_versions v ON v.book_id=b.id WHERE b.id=?
                """, (rs, row) -> new BookState(new BookInfoResult(rs.getString("title"), rs.getInt("quantity"),
                rs.getDouble("price")), rs.getLong("version"), rs.getBoolean("pending")), id)
                .stream().findFirst().orElseThrow(() -> new BookNotFoundException("Book not found: " + id));
    }

    public Entry entry(UUID key) {
        return db.query("SELECT * FROM catalog_writes WHERE operation_id=?", (rs, row) -> {
            int quantity = rs.getInt("request_quantity");
            Integer requestedQuantity = rs.wasNull() ? null : quantity;
            double price = rs.getDouble("request_price");
            Double requestedPrice = rs.wasNull() ? null : price;
            var update = requestedQuantity == null && requestedPrice == null
                    ? null : new UpdateRequest(requestedQuantity, requestedPrice);
            return new Entry(new Mutation(key, rs.getInt("book_id"), update), rs.getLong("base_version"),
                    rs.getLong("version"), new BookInfoResult(rs.getString("title"), rs.getInt("quantity"),
                    rs.getDouble("price")), Phase.valueOf(rs.getString("phase")));
        }, key.toString()).stream().findFirst().orElse(null);
    }

    @Transactional
    public Entry mutate(Mutation mutation, long base) {
        int id = mutation.bookId();
        var update = mutation.update();
        int changed = update == null ? books.decrementQuantity(id) : books.update(id, update.quantity(), update.price());
        long version = base;
        if (changed == 1) {
            version = Math.incrementExact(base);
            setVersion(id, version);
        }
        var result = book(id).book();
        Phase phase = changed == 1 ? Phase.APPLIED : Phase.ABORTING;
        db.update("""
                INSERT INTO catalog_writes
                  (operation_id, book_id, request_quantity, request_price, base_version, version, title, quantity, price, phase)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, mutation.key().toString(), id, update == null ? null : update.quantity(),
                update == null ? null : update.price(), base, version, result.getTitle(),
                result.getQuantity(), result.getPrice(), phase.name());
        return new Entry(mutation, base, version, result, phase);
    }

    public void mark(UUID key, Phase phase) {
        db.update("UPDATE catalog_writes SET phase=? WHERE operation_id=?", phase.name(), key.toString());
    }

    public List<Fence> pending() {
        return db.query("""
                SELECT book_id, operation_id, base_version FROM catalog_writes
                WHERE phase NOT IN ('DONE', 'ABORTED') ORDER BY rowid
                """, (rs, row) -> new Fence(rs.getInt(1), UUID.fromString(rs.getString(2)), rs.getLong(3)));
    }

    public UUID epoch() {
        return db.query("SELECT epoch FROM catalog_cache_session WHERE singleton=1",
                (rs, row) -> UUID.fromString(rs.getString(1))).stream().findFirst().orElse(null);
    }

    public void register(UUID epoch) {
        db.update("""
                INSERT INTO catalog_cache_session (singleton, epoch) VALUES (1, ?)
                ON CONFLICT(singleton) DO UPDATE SET epoch=excluded.epoch
                """, epoch.toString());
    }

    @Transactional
    public void apply(UUID key, Apply snapshot) {
        List<Apply> previous = db.query("""
                SELECT book_id, base_version, version, price, quantity FROM catalog_applies WHERE operation_id=?
                """, (rs, row) -> new Apply(rs.getInt(1), rs.getLong(2), rs.getLong(3), rs.getDouble(4), rs.getInt(5)),
                key.toString());
        if (!previous.isEmpty()) {
            if (!previous.get(0).equals(snapshot)) {
                throw CatalogFailure.conflict(key, "Replica operation payload differs from its recorded payload");
            }
            return;
        }
        int id = snapshot.bookId();
        if (book(id).version() != snapshot.baseVersion()) {
            throw new CatalogFailure(HttpStatus.CONFLICT, "VERSION_CONFLICT", "Unexpected replica predecessor", key);
        }
        books.update(id, snapshot.quantity(), snapshot.price());
        setVersion(id, snapshot.version());
        db.update("INSERT INTO catalog_applies VALUES (?, ?, ?, ?, ?, ?)", key.toString(), id,
                snapshot.baseVersion(), snapshot.version(), snapshot.price(), snapshot.quantity());
    }

    private void setVersion(int id, long version) {
        db.update("""
                INSERT INTO catalog_versions (book_id, version) VALUES (?, ?)
                ON CONFLICT(book_id) DO UPDATE SET version=excluded.version
                """, id, version);
    }
}
