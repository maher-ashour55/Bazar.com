package dos.catalogserver;

import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.web.server.context.WebServerApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.web.client.RestClient;

import static org.assertj.core.api.Assertions.assertThat;

class CatalogServerApplicationTests {
    @TempDir
    static Path directory;

    static ConfigurableApplicationContext context;
    static int port;
    static JdbcTemplate jdbc;

    @BeforeAll
    static void start() {
        context = new SpringApplicationBuilder(CatalogServerApplication.class)
                .run("--server.port=0", "--server.address=127.0.0.1",
                        "--spring.datasource.url=jdbc:sqlite:" + directory.resolve("catalog.db"));
        port = ((WebServerApplicationContext) context).getWebServer().getPort();
        jdbc = context.getBean(JdbcTemplate.class);
    }

    @AfterAll
    static void stop() {
        if (context != null) {
            context.close();
        }
    }

    @Test
    void combinedUpdateIsAtomicAndInvalidInputsLeaveTheRowUnchanged() {
        assertThat(update(1, "{\"price\":0,\"quantity\":0}")).isEqualTo(200);
        for (String invalid : List.of("{\"price\":-1,\"quantity\":10}", "{\"quantity\":-1}", "{}",
                "{\"quantity\":2.5}", "{\"price\":\"2\"}", "{\"price\":1e400}", "{\"price\":-1e-5000}", "{",
                "{\"quantity\":1} {}", "{\"quantity\":1,\"quantity\":2}")) {
            assertThat(update(1, invalid)).as(invalid).isEqualTo(400);
        }
        assertThat(jdbc.queryForMap("SELECT quantity, price FROM books WHERE id=1"))
                .containsEntry("quantity", 0).containsEntry("price", 0.0);
        assertThat(update(999, "{\"price\":1}")).isEqualTo(404);
    }

    @Test
    void onlyOneConcurrentDecrementCanConsumeTheLastCopy() throws Exception {
        assertThat(update(2, "{\"quantity\":1}")).isEqualTo(200);
        var pool = Executors.newFixedThreadPool(2);
        var start = new CyclicBarrier(2);
        Callable<Integer> decrement = () -> {
            start.await(5, TimeUnit.SECONDS);
            return client().post().uri("/decrement/2").exchange((request, response) -> response.getStatusCode().value());
        };
        try {
            var first = pool.submit(decrement);
            var second = pool.submit(decrement);
            assertThat(List.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)))
                    .containsExactlyInAnyOrder(200, 409);
            assertThat(jdbc.queryForObject("SELECT quantity FROM books WHERE id=2", Integer.class)).isZero();
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void freshDatabaseHasSevenBooksWithStableIds() {
        assertThat(jdbc.queryForList("SELECT id FROM books ORDER BY id", Integer.class))
                .containsExactly(1, 2, 3, 4, 5, 6, 7);
        assertThat(jdbc.queryForList("SELECT title FROM books WHERE id >= 5 ORDER BY id", String.class))
                .containsExactly("How to finish Project 3 on time", "Why theory classes are so hard.",
                        "Spring in the Pioneer Valley");
    }

    @Test
    void initializationPreservesPriceAndStock() {
        assertThat(update(4, "{\"price\":27.5,\"quantity\":1}")).isEqualTo(200);
        new ResourceDatabasePopulator(new ClassPathResource("schema.sql"), new ClassPathResource("data.sql"))
                .execute(context.getBean(DataSource.class));
        assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM books", Integer.class)).isEqualTo(7);
        assertThat(jdbc.queryForMap("SELECT quantity, price FROM books WHERE id=4"))
                .containsEntry("quantity", 1).containsEntry("price", 27.5);
    }

    private int update(int id, String body) {
        return client().put().uri("/update/{id}", id).header("Content-Type", "application/json")
                .body(body).exchange((request, response) -> response.getStatusCode().value());
    }

    private RestClient client() {
        return RestClient.create("http://localhost:" + port + "/api/catalog");
    }
}
