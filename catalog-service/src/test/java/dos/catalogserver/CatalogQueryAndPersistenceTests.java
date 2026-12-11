package dos.catalogserver;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogQueryAndPersistenceTests {
    @TempDir Path directory;

    @Test
    void preservesExistingLab1RecordsAndSupportsTopicAndInfoQueriesAcrossRestarts() throws Exception {
        var file = directory.resolve("lab1.db");
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + file);
             var sql = connection.createStatement()) {
            sql.execute("""
                    CREATE TABLE books (
                      id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT NOT NULL, topic TEXT NOT NULL,
                      quantity INTEGER NOT NULL DEFAULT 0, price REAL NOT NULL DEFAULT 0
                    )
                    """);
            sql.execute("""
                    INSERT INTO books VALUES
                    (1, 'How to get a good grade in DOS in 40 minutes a day.', 'distributed systems', 10, 40),
                    (2, 'RPCs for Noobs.', 'distributed systems', 2, 71.25),
                    (3, 'Xen and the Art of Surviving Undergraduate School.', 'undergraduate school', 7, 45),
                    (4, 'Cooking for the Impatient Undergrad.', 'undergraduate school', 8, 35)
                    """);
        }
        UUID key = UUID.randomUUID();
        try (var catalog = new CatalogFixture(file, 0)) {
            var search = catalog.http.get().uri("/api/catalog/search/{topic}", "distributed systems")
                    .exchange(CatalogFixture::reply);
            assertThat(search.status()).isEqualTo(200);
            assertThat(search.body().size()).isEqualTo(3);
            assertThat(search.body().get(0).path("id").intValue()).isEqualTo(1);
            assertThat(search.body().get(2).path("id").intValue()).isEqualTo(5);
            assertThat(catalog.get("/api/catalog/search/unknown").status()).isEqualTo(404);
            assertThat(catalog.get("/api/catalog/info/99").status()).isEqualTo(404);
            assertThat(catalog.get("/api/catalog/info/bad").status()).isEqualTo(400);

            var book = catalog.get("/api/catalog/info/2").body();
            assertThat(book.path("title").stringValue()).isEqualTo("RPCs for Noobs.");
            assertThat(book.path("quantity").intValue()).isEqualTo(2);
            assertThat(book.path("price").doubleValue()).isEqualTo(71.25);
            assertThat(catalog.update(2, key, "{\"quantity\":6,\"price\":26.5}").status()).isEqualTo(200);
        }
        try (var restarted = new CatalogFixture(file, 0)) {
            var book = restarted.get("/api/catalog/info/2").body();
            assertThat(book.path("quantity").intValue()).isEqualTo(6);
            assertThat(book.path("price").doubleValue()).isEqualTo(26.5);
            assertThat(restarted.update(2, key, "{\"quantity\":6,\"price\":26.5}").status()).isEqualTo(200);
            assertThat(restarted.db.queryForObject("SELECT COUNT(*) FROM books", Integer.class)).isEqualTo(7);
            assertThat(restarted.db.queryForObject("SELECT version FROM catalog_versions WHERE book_id=2",
                    Long.class)).isEqualTo(1);
        }
    }

    @Test
    void journalWriteFailureRollsBackCombinedBookAndVersionUpdate() {
        try (var catalog = new CatalogFixture(directory.resolve("rollback.db"), 0)) {
            catalog.db.execute("""
                    CREATE TRIGGER reject_test_write BEFORE INSERT ON catalog_writes
                    BEGIN SELECT RAISE(ABORT, 'fixture rejected the journal entry'); END;
                    """);
            UUID key = UUID.randomUUID();
            String update = "{\"quantity\":22,\"price\":12.25}";
            assertThat(catalog.update(2, key, update).status()).isEqualTo(503);
            assertThat(catalog.db.queryForMap("SELECT quantity, price FROM books WHERE id=2"))
                    .containsEntry("quantity", 5).containsEntry("price", 50.0);
            assertThat(catalog.db.queryForObject("SELECT COUNT(*) FROM catalog_versions", Integer.class)).isZero();
            catalog.db.execute("DROP TRIGGER reject_test_write");
            assertThat(catalog.update(2, key, update).status()).isEqualTo(200);
            assertThat(catalog.db.queryForMap("SELECT quantity, price FROM books WHERE id=2"))
                    .containsEntry("quantity", 22).containsEntry("price", 12.25);
        }
    }
}
