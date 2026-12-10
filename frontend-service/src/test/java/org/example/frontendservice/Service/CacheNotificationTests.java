package org.example.frontendservice.Service;

import java.util.List;
import java.util.UUID;

import org.example.frontendservice.Controller.CacheNotificationController;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import tools.jackson.databind.json.JsonMapper;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

class CacheNotificationTests {
    private static final UUID EPOCH = UUID.randomUUID();
    private static final UUID OP = UUID.randomUUID();
    private final BookInfoCache cache = new BookInfoCache(new JsonMapper(), 256);
    private final CacheWriteCoordinator coordinator = new CacheWriteCoordinator(cache, true);
    private final MockMvc mvc = MockMvcBuilders.standaloneSetup(new CacheNotificationController(coordinator)).build();

    @BeforeEach
    void startSession() {
        coordinator.install(EPOCH, List.of());
        var book = ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON)
                .body("{\"title\":\"Book\",\"quantity\":10,\"price\":5}".getBytes(UTF_8));
        cache.store(1, book);
        cache.store(2, book);
    }

    @Test
    void acknowledgementFollowsEvictionAndUnrelatedEntrySurvives() throws Exception {
        invalidate(1, OP, EPOCH, 200);
        assertThat(cache.get(1)).isNull();
        assertThat(cache.get(2)).isNotNull();
        invalidate(1, OP, EPOCH, 200);
        invalidate(3, UUID.randomUUID(), EPOCH, 200);
    }

    @Test
    void completionMustMatchOperationVersionAndOutcome() throws Exception {
        invalidate(1, OP, EPOCH, 200);
        complete(1, OP, "COMMITTED", "9", 409);
        complete(1, OP, "UNKNOWN", "8", 400);
        complete(2, OP, "COMMITTED", "8", 409);
        complete(1, OP, "COMMITTED", "8", 200);
        complete(1, OP, "COMMITTED", "8", 200);
        complete(1, OP, "ABORTED", "7", 409);
        invalidate(1, OP, EPOCH, 200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "{}", "{\"operationId\":\"invalid\"}", "{\"baseVersion\":-1}"})
    void rejectsInvalidJsonOrMissingFieldsWithoutEvicting(String body) throws Exception {
        mvc.perform(post("/internal/cache/invalidate/1").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", OP).content(body)).andExpect(status().isBadRequest());
        assertThat(cache.get(1)).isNotNull();
    }

    @Test
    void rejectsWrongIdHeaderEpochAndUnsupportedMedia() throws Exception {
        invalidate(0, OP, EPOCH, 400);
        invalidate(1, OP, UUID.randomUUID(), 409);
        mvc.perform(post("/internal/cache/invalidate/1").contentType(MediaType.APPLICATION_JSON)
                .content(invalidateBody(OP, EPOCH))).andExpect(status().isBadRequest());
        mvc.perform(post("/internal/cache/invalidate/1").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", UUID.randomUUID()).content(invalidateBody(OP, EPOCH)))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/internal/cache/invalidate/1").contentType(MediaType.TEXT_PLAIN)
                .header("Idempotency-Key", OP).content(invalidateBody(OP, EPOCH)))
                .andExpect(status().isUnsupportedMediaType());
        assertThat(cache.get(1)).isNotNull();
    }

    @Test
    void emptyValueCacheDoesNotPreventCallbackButDisabledProtocolCannotAcknowledge() throws Exception {
        cache.clear();
        invalidate(1, OP, EPOCH, 200);
        MockMvc disabled = MockMvcBuilders.standaloneSetup(
                new CacheNotificationController(new CacheWriteCoordinator(cache, false))).build();
        disabled.perform(post("/internal/cache/invalidate/1").contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", OP).content(invalidateBody(OP, EPOCH)))
                .andExpect(status().isServiceUnavailable());
    }

    private void invalidate(int book, UUID operation, UUID epoch, int status) throws Exception {
        var result = mvc.perform(post("/internal/cache/invalidate/" + book).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", operation).content(invalidateBody(operation, epoch)))
                .andExpect(status().is(status));
        if (status == 200) {
            result.andExpect(jsonPath("$.state").value("FENCED"))
                    .andExpect(jsonPath("$.operationId").value(operation.toString()))
                    .andExpect(jsonPath("$.epoch").value(epoch.toString()));
        }
    }

    private void complete(int book, UUID operation, String outcome, String version, int status) throws Exception {
        var result = mvc.perform(post("/internal/cache/complete/" + book).contentType(MediaType.APPLICATION_JSON)
                .header("Idempotency-Key", operation)
                .content("{\"operationId\":\"" + operation + "\",\"epoch\":\"" + EPOCH
                        + "\",\"outcome\":\"" + outcome + "\",\"version\":" + version + "}"))
                .andExpect(status().is(status));
        if (status == 200) {
            result.andExpect(jsonPath("$.state").value("RELEASED"))
                    .andExpect(jsonPath("$.operationId").value(operation.toString()))
                    .andExpect(jsonPath("$.epoch").value(EPOCH.toString()));
        }
    }

    private static String invalidateBody(UUID operation, UUID epoch) {
        return "{\"operationId\":\"" + operation + "\",\"epoch\":\"" + epoch + "\",\"baseVersion\":7}";
    }
}
