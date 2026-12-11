package dos.project.Repository;

import dos.project.Model.ReplicatedOrder;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

@Repository
public class OrderOperationRepository {
    public enum State { RECEIVED, DECREMENT_SENT, CATALOG_CONFIRMED, LOCAL_SAVED, SUCCEEDED, REJECTED, APPLIED }
    public record Operation(UUID operationId, ReplicatedOrder order, State state, int errorStatus, String error) { }
    public record Recoverable(UUID operationId, int bookId) { }

    private final JdbcTemplate jdbc;

    public OrderOperationRepository(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    public boolean reserve(UUID operationId, int bookId) {
        return jdbc.update("""
                INSERT INTO order_operations(operation_id, order_id, book_id, state)
                VALUES (?, ?, ?, 'RECEIVED') ON CONFLICT(operation_id) DO NOTHING
                """, operationId.toString(), UUID.randomUUID().toString(), bookId) == 1;
    }

    public Operation find(UUID operationId) {
        List<Operation> found = jdbc.query("SELECT * FROM order_operations WHERE operation_id = ?", (rs, row) -> {
            String time = rs.getString("purchased_at");
            var order = new ReplicatedOrder(UUID.fromString(rs.getString("order_id")), rs.getInt("book_id"),
                    rs.getString("title"), time == null ? null : Instant.parse(time));
            return new Operation(operationId, order, State.valueOf(rs.getString("state")),
                    rs.getInt("error_status"), rs.getString("error"));
        }, operationId.toString());
        return found.isEmpty() ? null : found.get(0);
    }

    public void markSent(UUID operationId) {
        requireTransition(jdbc.update("UPDATE order_operations SET state='DECREMENT_SENT' WHERE operation_id=? AND state='RECEIVED'",
                operationId.toString()));
    }

    public void reject(UUID operationId, int status, String error) {
        requireTransition(jdbc.update("""
                UPDATE order_operations SET state='REJECTED', error_status=?, error=?
                WHERE operation_id=? AND state IN ('RECEIVED','DECREMENT_SENT')
                """, status, error, operationId.toString()));
    }

    public void confirmCatalog(UUID operationId, ReplicatedOrder order) {
        requireTransition(jdbc.update("""
                UPDATE order_operations SET state='CATALOG_CONFIRMED', title=?, purchased_at=?
                WHERE operation_id=? AND state='DECREMENT_SENT'
                """, order.title(), order.purchasedAt().toString(), operationId.toString()));
    }

    @Transactional
    public void saveLocal(UUID operationId, ReplicatedOrder order) {
        requireTransition(jdbc.update("""
                UPDATE order_operations SET state='LOCAL_SAVED'
                WHERE operation_id=? AND state='CATALOG_CONFIRMED'
                """, operationId.toString()));
        insertOrder(order);
    }

    public void acknowledge(UUID operationId) {
        requireTransition(jdbc.update("UPDATE order_operations SET state='SUCCEEDED' WHERE operation_id=? AND state='LOCAL_SAVED'",
                operationId.toString()));
    }

    public List<Recoverable> replayableOnStartup(int limit) {
        return jdbc.query("""
                SELECT operation_id, book_id FROM order_operations
                WHERE state IN ('CATALOG_CONFIRMED','LOCAL_SAVED') ORDER BY rowid LIMIT ?
                """, (rs, row) -> new Recoverable(UUID.fromString(rs.getString(1)), rs.getInt(2)), limit);
    }

    public void checkLocalStorage() {
        jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM orders LIMIT 1)", Integer.class);
        jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT 1 FROM order_operations LIMIT 1)", Integer.class);
    }

    @Transactional
    public boolean apply(UUID operationId, ReplicatedOrder order) {
        int changed = jdbc.update("""
                INSERT INTO order_operations(operation_id,order_id,book_id,title,purchased_at,state)
                VALUES (?,?,?,?,?,'APPLIED') ON CONFLICT DO NOTHING
                """, operationId.toString(), order.orderId().toString(), order.bookId(), order.title(),
                order.purchasedAt().toString());
        if (changed == 1) {
            insertOrder(order);
            return true;
        }
        var existing = find(operationId);
        return existing != null && existing.state() == State.APPLIED && existing.order().equals(order);
    }

    private void insertOrder(ReplicatedOrder order) {
        jdbc.update("INSERT INTO orders(book_id,title,purchased_at) VALUES (?,?,?)",
                order.bookId(), order.title(), order.purchasedAt().toString());
    }

    private static void requireTransition(int count) {
        if (count != 1) {
            throw new org.springframework.dao.OptimisticLockingFailureException("Unexpected Order operation state");
        }
    }
}
