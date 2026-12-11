package dos.project;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import dos.project.Client.CatalogClient;
import dos.project.Controller.OrderController;
import dos.project.Repository.OrderRepository;
import dos.project.Service.OrderService;
import dos.project.Service.ReplicatedOrderService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;

import static java.util.concurrent.TimeUnit.SECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
class OrderPurchaseTests {
    private static final String LOOKUP = "GET /api/catalog/info/2";
    private static final String DECREMENT = "POST /api/catalog/decrement/2";
    private static final String IN_STOCK = "{\"title\":\"RPCs for Noobs.\",\"quantity\":1,\"price\":50}";
    private static final String NO_STOCK = "{\"title\":\"RPCs for Noobs.\",\"quantity\":0,\"price\":50}";

    private final List<String> sequence = new CopyOnWriteArrayList<>();
    private final OrderRepository repository = mock(OrderRepository.class);
    private HttpServer catalog;
    private MockMvc mvc;
    private String catalogUrl;

    @BeforeEach
    void setUp() throws IOException {
        catalog = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        catalogUrl = "http://127.0.0.1:" + catalog.getAddress().getPort();
        catalog.start();
        mvc = createMvc(Duration.ofSeconds(2));
    }

    @AfterEach
    void stopCatalog() {
        if (catalog != null) {
            catalog.stop(0);
        }
    }

    @Test
    void queriesThenAtomicallyDecrementsBeforeSaving(CapturedOutput output) throws Exception {
        inStock();
        serve("/api/catalog/decrement/2", 200, NO_STOCK);
        when(repository.save(2, "RPCs for Noobs.")).thenAnswer(invocation -> {
            sequence.add("SAVE");
            return null;
        });

        mvc.perform(post("/api/order/purchase/2"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.message").value("bought book RPCs for Noobs."));
        assertThat(sequence).containsExactly(LOOKUP, DECREMENT, "SAVE");
        verify(repository).save(2, "RPCs for Noobs.");
        assertThat(output).contains("service=order operation=purchase bookId=2 status=200 availability=verified",
                "decrement=applied persistence=saved durationMs=");
    }

    @Test
    void rejectsMissingBook() throws Exception {
        serve("/api/catalog/info/2", 404, "{\"error\":\"not found\"}");
        assertRejected(404, LOOKUP);
    }

    @Test
    void rejectsInvalidIdentifiersWithoutContactingCatalog() throws Exception {
        mvc.perform(post("/api/order/purchase/not-a-number")).andExpect(status().isBadRequest());
        mvc.perform(post("/api/order/purchase/0")).andExpect(status().isBadRequest());
        assertThat(sequence).isEmpty();
        verifyNoInteractions(repository);
    }

    @Test
    void rejectsInitiallyUnavailableBookWithoutDecrementing() throws Exception {
        serve("/api/catalog/info/2", 200, NO_STOCK);
        assertRejected(409, LOOKUP);
    }

    @Test
    void rejectsPurchaseWhenAnotherRequestConsumesTheLastCopy(CapturedOutput output) throws Exception {
        inStock();
        serve("/api/catalog/decrement/2", 409, "{\"error\":\"out of stock\"}");
        assertRejected(409, LOOKUP, DECREMENT);
        assertThat(output).contains("bookId=2 stage=decrement status=409");
    }

    @Test
    void failedDecrementDoesNotSaveAndDoesNotExposeCatalogDiagnostics() throws Exception {
        inStock();
        serve("/api/catalog/decrement/2", 500, "{\"trace\":\"internal diagnostics\"}");
        mvc.perform(post("/api/order/purchase/2"))
                .andExpect(status().isBadGateway())
                .andExpect(jsonPath("$.error").value("Catalog could not process the request"));
        assertThat(sequence).containsExactly(LOOKUP, DECREMENT);
        verifyNoInteractions(repository);
    }

    @Test
    void decrementWithMissingStockFieldDoesNotSave() throws Exception {
        inStock();
        serve("/api/catalog/decrement/2", 200, "{\"title\":\"RPCs for Noobs.\"}");
        assertRejected(502, LOOKUP, DECREMENT);
    }

    @Test
    void catalogConnectionFailureDoesNotSave() throws Exception {
        stopCatalog();
        catalog = null;
        assertRejected(503);
    }

    @Test
    void catalogDecrementTimeoutDoesNotRetryOrSave() throws Exception {
        inStock();
        CountDownLatch finish = new CountDownLatch(1);
        catalog.createContext("/api/catalog/decrement/2", exchange -> {
            try (exchange) {
                sequence.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                finish.await(5, SECONDS);
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        });
        mvc = createMvc(Duration.ofMillis(700));
        try {
            assertRejected(504, LOOKUP, DECREMENT);
        } finally {
            finish.countDown();
        }
    }

    @Test
    void persistenceFailureIsNotReportedAsSuccess(CapturedOutput output) throws Exception {
        inStock();
        serve("/api/catalog/decrement/2", 200, NO_STOCK);
        when(repository.save(2, "RPCs for Noobs."))
                .thenThrow(new DataAccessResourceFailureException("internal diagnostics"));
        mvc.perform(post("/api/order/purchase/2"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().json("{\"error\":\"Could not save order\"}"));
        assertThat(sequence).containsExactly(LOOKUP, DECREMENT);
        verify(repository).save(2, "RPCs for Noobs.");
        assertThat(output).contains("bookId=2 stage=persistence status=500")
                .doesNotContain("internal diagnostics");
    }

    private MockMvc createMvc(Duration readTimeout) {
        CatalogClient client = new CatalogClient(catalogUrl, Duration.ofSeconds(1), readTimeout);
        return MockMvcBuilders.standaloneSetup(new OrderController(new OrderService(client, repository),
                mock(ReplicatedOrderService.class))).build();
    }

    private void inStock() {
        serve("/api/catalog/info/2", 200, IN_STOCK);
    }

    private void serve(String path, int status, String json) {
        catalog.createContext(path, exchange -> {
            try (HttpExchange response = exchange) {
                sequence.add(exchange.getRequestMethod() + " " + exchange.getRequestURI());
                byte[] body = json.getBytes(StandardCharsets.UTF_8);
                response.getResponseHeaders().set("Content-Type", "application/json");
                response.sendResponseHeaders(status, body.length);
                response.getResponseBody().write(body);
            }
        });
    }

    private void assertRejected(int status, String... expectedRequests) throws Exception {
        mvc.perform(post("/api/order/purchase/2"))
                .andExpect(status().is(status))
                .andExpect(jsonPath("$.error").isString());
        assertThat(sequence).containsExactly(expectedRequests);
        verifyNoInteractions(repository);
    }
}
