
package dos.catalogserver.Repository;

import dos.catalogserver.Model.Book;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.BeanPropertyRowMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public class BookRepository {

    @Autowired
    private JdbcTemplate jdbcTemplate;

    public List<Book> findByTopic(String topic) {
        String sql = "SELECT * FROM books WHERE topic = ? ORDER BY id";
        return jdbcTemplate.query(
                sql,
                new BeanPropertyRowMapper<>(Book.class),
                topic
        );
    }

    public Optional<Book> findById(int id) {
        String sql = "SELECT * FROM books WHERE id = ?";

        try {
            Book book = jdbcTemplate.queryForObject(
                    sql,
                    new BeanPropertyRowMapper<>(Book.class),
                    id
            );

            return Optional.ofNullable(book);

        } catch (EmptyResultDataAccessException ex) {
            return Optional.empty();
        }
    }

    public int update(int id, Integer quantity, Double price) {
        return jdbcTemplate.update("""
                UPDATE books SET quantity = COALESCE(?, quantity), price = COALESCE(?, price)
                WHERE id = ?
                """, quantity, price, id);
    }

    // Atomically decrement stock only when quantity is available.
    // Returns 1 if successful, or 0 if out of stock.
    public int decrementQuantity(int id) {
        String sql = "UPDATE books SET quantity = quantity - 1 WHERE id = ? AND quantity > 0";
        return jdbcTemplate.update(sql, id);
    }
}
