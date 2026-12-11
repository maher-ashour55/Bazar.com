package dos.project;

import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.sqlite.SQLiteDataSource;
import dos.project.config.OrderReplicaSettings;

import static org.assertj.core.api.Assertions.*;

class OrderReplicaSettingsTests {
    @TempDir Path directory;

    @Test
    void legacyAndFixedReplicaRolesUseTheDocumentedBudgets() {
        assertThat(settings(false, "order-1", "", "", "jdbc:sqlite:orders.db", 500).enabled()).isFalse();
        var first = settings(true, "order-1", "http://order-1:8082/", "http://order-2:8082", db("one"), 500);
        var second = settings(true, "order-2", "http://order-1:8082", "http://order-1:8082/", db("two"), 500);
        assertThat(first.coordinator()).isTrue();
        assertThat(second.coordinator()).isFalse();
        assertThat(first.peerUrl().toString()).isEqualTo("http://order-2:8082");
        assertThat(second.coordinatorUrl()).isEqualTo(second.peerUrl());
        assertThat(second.forwardTimeout()).isEqualTo(Duration.ofSeconds(25));
        assertThat(second.replicationTimeout()).isEqualTo(Duration.ofMillis(1500));
    }

    @Test
    void invalidDeploymentSettingsFailEarly() {
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "other", "http://order-1", "http://order-2", db("one"), 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-1", "", "http://order-2", db("one"), 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-1", "http://order-1", "ftp://order-2", db("one"), 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-1", "http://order-1", "http://order-1:8082", db("one"), 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-2", "http://order-1", "http://other", db("one"), 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-1", "http://order-1", "http://order-2", "jdbc:sqlite::memory:", 500));
        assertThatIllegalArgumentException().isThrownBy(() ->
                settings(true, "order-1", "http://order-1", "http://order-2", db("one"), 0));
    }

    @Test
    void initializationCreatesSeparateFilesAndPreservesAnExistingLegacyRow() {
        JdbcTemplate legacy = initialize(db("legacy"));
        legacy.update("INSERT INTO orders(book_id,title,purchased_at) VALUES (2,'Legacy','2026-12-11T00:00:00Z')");
        JdbcTemplate reopened = initialize(db("legacy"));
        JdbcTemplate independent = initialize(db("peer"));
        assertThat(reopened.queryForObject("SELECT title FROM orders", String.class)).isEqualTo("Legacy");
        assertThat(independent.queryForObject("SELECT COUNT(*) FROM orders", Integer.class)).isZero();
    }

    private JdbcTemplate initialize(String url) {
        var dataSource = new SQLiteDataSource();
        dataSource.setUrl(url);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql")).execute(dataSource);
        return new JdbcTemplate(dataSource);
    }

    private String db(String name) {
        return "jdbc:sqlite:" + directory.resolve(name + ".db");
    }

    private static OrderReplicaSettings settings(boolean enabled, String id, String coordinator, String peer,
                                                  String db, long connect) {
        return new OrderReplicaSettings(enabled, id, coordinator, peer, db, 8082, connect, 1500, 30000);
    }
}
