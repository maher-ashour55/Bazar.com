package org.example.frontendservice;

import java.net.ConnectException;
import java.net.URI;
import java.net.http.HttpTimeoutException;
import java.util.List;

import org.example.frontendservice.Controller.FrontendController;
import org.example.frontendservice.Controller.FrontendErrorHandler;
import org.example.frontendservice.Service.BookInfoCache;
import org.example.frontendservice.Service.CacheWriteCoordinator;
import org.example.frontendservice.Service.FrontendService;
import org.example.frontendservice.config.BackendReplicas;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.client.RestTemplate;
import tools.jackson.databind.json.JsonMapper;

import static org.springframework.http.HttpMethod.GET;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.http.HttpMethod.POST;
import static org.springframework.http.MediaType.APPLICATION_JSON;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@ExtendWith(OutputCaptureExtension.class)
class FrontendControllerTests {
    private static final BackendReplicas BACKENDS = new BackendReplicas(
            List.of(URI.create("http://backend.test/catalog")), List.of(URI.create("http://backend.test/order")));

    private MockRestServiceServer backend;
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        RestTemplate client = new RestTemplate();
        backend = MockRestServiceServer.bindTo(client).build();
        var cache = new BookInfoCache(new JsonMapper(), 256);
        FrontendService service = new FrontendService(client, BACKENDS, cache, new CacheWriteCoordinator(cache, false), false);
        mvc = MockMvcBuilders.standaloneSetup(new FrontendController(service))
                .setControllerAdvice(new FrontendErrorHandler()).build();
    }

    @AfterEach
    void verifyBackendRequests() {
        backend.verify();
    }

    @Test
    void searchPreservesTheResultArray(CapturedOutput output) throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/search/distributed%20systems"))
                .andExpect(method(GET))
                .andRespond(withSuccess("[{\"id\":2,\"title\":\"RPCs for Noobs.\"}]", APPLICATION_JSON));

        mvc.perform(get("/search/{topic}", "distributed systems"))
                .andExpect(status().is(200))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$[0].id").value(2));
        assertThat(output).contains("service=frontend operation=search backend=catalog method=GET status=200");
    }

    @Test
    void infoPreservesBookFields() throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/info/2"))
                .andExpect(method(GET))
                .andRespond(withSuccess("{\"title\":\"RPCs for Noobs.\",\"quantity\":5,\"price\":50}", APPLICATION_JSON));

        mvc.perform(get("/info/2"))
                .andExpect(status().is(200))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.quantity").value(5));
    }

    @Test
    void purchasePreservesTheMessage() throws Exception {
        backend.expect(requestTo("http://backend.test/order/purchase/2"))
                .andExpect(method(POST))
                .andRespond(withSuccess("{\"message\":\"bought book RPCs for Noobs.\"}", APPLICATION_JSON));

        mvc.perform(post("/purchase/2"))
                .andExpect(status().is(200))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.message").value("bought book RPCs for Noobs."));
    }

    @Test
    void preservesPurchaseIdentityAndPendingEnvelopeAcrossTheGateway() throws Exception {
        String key = "3c458b19-6f3f-4f19-ab18-3b6a7217f145";
        backend.expect(requestTo("http://backend.test/order/purchase/2"))
                .andExpect(method(POST))
                .andExpect(org.springframework.test.web.client.match.MockRestRequestMatchers.header("Idempotency-Key", key))
                .andRespond(withStatus(HttpStatus.SERVICE_UNAVAILABLE).contentType(APPLICATION_JSON)
                        .body("{\"code\":\"WRITE_PENDING\",\"operationId\":\"" + key + "\"}"));

        mvc.perform(post("/purchase/2").header("Idempotency-Key", key))
                .andExpect(status().isServiceUnavailable())
                .andExpect(header().string("Idempotency-Key", key))
                .andExpect(jsonPath("$.operationId").value(key))
                .andExpect(jsonPath("$.code").value("WRITE_PENDING"));
    }

    @Test
    void missingBookPreservesCatalog404() throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/info/999"))
                .andExpect(method(GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(APPLICATION_JSON).body("{\"error\":\"Book not found\"}"));

        mvc.perform(get("/info/999"))
                .andExpect(status().is(404))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Book not found"));
    }

    @Test
    void missingTopicPreservesCatalog404() throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/search/unknown"))
                .andExpect(method(GET))
                .andRespond(withStatus(HttpStatus.NOT_FOUND).contentType(APPLICATION_JSON).body("{\"error\":\"No books found\"}"));

        mvc.perform(get("/search/unknown"))
                .andExpect(status().is(404))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("No books found"));
    }

    @Test
    void outOfStockPreservesOrder409AndJson() throws Exception {
        backend.expect(requestTo("http://backend.test/order/purchase/2"))
                .andExpect(method(POST))
                .andRespond(withStatus(HttpStatus.CONFLICT).contentType(APPLICATION_JSON).body("{\"error\":\"Item out of stock\"}"));

        mvc.perform(post("/purchase/2"))
                .andExpect(status().is(409))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Item out of stock"));
    }

    @Test
    void backendConnectionFailureReturns503(CapturedOutput output) throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/info/2"))
                .andExpect(method(GET))
                .andRespond(withException(new ConnectException("connection refused")));

        mvc.perform(get("/info/2"))
                .andExpect(status().is(503))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Backend service unavailable"));
        assertThat(output).contains("status=503 outcome=unavailable").doesNotContain("connection refused");
    }

    @Test
    void backendTimeoutReturns504(CapturedOutput output) throws Exception {
        backend.expect(requestTo("http://backend.test/order/purchase/2"))
                .andExpect(method(POST))
                .andRespond(withException(new HttpTimeoutException("read timed out")));

        mvc.perform(post("/purchase/2"))
                .andExpect(status().is(504))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Backend request timed out"));
        assertThat(output).contains("status=504 outcome=timeout").doesNotContain("read timed out");
    }

    @Test
    void backendServerErrorKeepsStatusButHidesDiagnostics() throws Exception {
        backend.expect(requestTo("http://backend.test/catalog/info/2"))
                .andExpect(method(GET))
                .andRespond(withServerError().contentType(APPLICATION_JSON).body("{\"trace\":\"internal diagnostics\"}"));

        mvc.perform(get("/info/2"))
                .andExpect(status().is(500))
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(jsonPath("$.error").value("Backend rejected or could not process the request"));
    }

    @Test
    void rejectsMalformedAndNonpositiveBookIdsWithoutCallingBackend() throws Exception {
        mvc.perform(get("/info/not-a-number"))
                .andExpect(status().isBadRequest())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON));
        mvc.perform(post("/purchase/0"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.error").value("Book identifier must be positive"));
    }

    @Test
    void unexpectedLocalErrorUsesASafeJsonResponse() throws Exception {
        var cache = new BookInfoCache(new JsonMapper(), 256);
        FrontendService service = new FrontendService(new RestTemplate(), BACKENDS, cache,
                new CacheWriteCoordinator(cache, false), false) {
            @Override
            public org.springframework.http.ResponseEntity<?> info(int id) {
                throw new IllegalStateException("internal diagnostics");
            }
        };
        MockMvc failingMvc = MockMvcBuilders.standaloneSetup(new FrontendController(service))
                .setControllerAdvice(new FrontendErrorHandler()).build();

        failingMvc.perform(get("/info/2"))
                .andExpect(status().isInternalServerError())
                .andExpect(content().contentTypeCompatibleWith(APPLICATION_JSON))
                .andExpect(content().json("{\"error\":\"Could not process the request\"}"));
    }
}
