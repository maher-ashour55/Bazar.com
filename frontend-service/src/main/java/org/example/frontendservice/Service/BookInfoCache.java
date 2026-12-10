package org.example.frontendservice.Service;

import java.util.LinkedHashMap;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectReader;
import tools.jackson.databind.json.JsonMapper;

@Component
public final class BookInfoCache {
    private static final Logger log = LoggerFactory.getLogger(BookInfoCache.class);
    private static final MediaType JSON_SUBTYPE = new MediaType("application", "*+json");

    private final LinkedHashMap<Integer, Entry> entries = new LinkedHashMap<>(16, 0.75f, true);
    private final int capacity;
    private final CacheMetrics metrics = new CacheMetrics();
    private final ObjectReader reader;

    @Autowired
    public BookInfoCache(JsonMapper mapper, @Value("${cache.max-entries:256}") String capacity) {
        this(mapper, parseCapacity(capacity));
    }

    public BookInfoCache(JsonMapper mapper, int capacity) {
        if (capacity <= 0) {
            throw new IllegalArgumentException("cache.max-entries must be positive");
        }
        this.capacity = capacity;
        reader = mapper.reader().with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS,
                DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY);
    }

    private static int parseCapacity(String value) {
        try {
            return Integer.parseInt(value.strip());
        } catch (NumberFormatException ex) {
            throw new IllegalArgumentException("cache.max-entries must be a positive integer");
        }
    }

    ResponseEntity<byte[]> get(int id) {
        requirePositiveId(id);
        Entry entry;
        synchronized (entries) {
            entry = entries.get(id);
        }
        // Store owns the original snapshot. Every response gets its own copy of those bytes.
        return entry == null ? null : ResponseEntity.ok().contentType(entry.contentType()).body(entry.body().clone());
    }

    boolean store(int id, ResponseEntity<?> response) {
        requirePositiveId(id);
        if (response == null || response.getStatusCode().value() != 200
                || !(response.getBody() instanceof byte[] body)) {
            return false;
        }
        MediaType contentType = response.getHeaders().getContentType();
        if (contentType == null || (!MediaType.APPLICATION_JSON.includes(contentType)
                && !JSON_SUBTYPE.includes(contentType))) {
            return false;
        }

        byte[] snapshot = body.clone();
        if (!validBook(id, snapshot)) {
            return false;
        }
        Integer evictedId = null;
        synchronized (entries) {
            entries.put(id, new Entry(contentType, snapshot));
            metrics.insertions.increment();
            if (entries.size() > capacity) {
                var oldest = entries.keySet().iterator();
                evictedId = oldest.next();
                oldest.remove();
                metrics.evictions.increment();
            }
        }
        if (evictedId != null) {
            log.debug("service=frontend cache=evicted bookId={}", evictedId);
        }
        log.debug("service=frontend cache=stored bookId={}", id);
        return true;
    }

    boolean remove(int id) {
        requirePositiveId(id);
        synchronized (entries) {
            return entries.remove(id) != null;
        }
    }

    void clear() {
        synchronized (entries) {
            entries.clear();
        }
    }

    CacheMetrics metrics() {
        return metrics;
    }

    public CacheMetrics.Snapshot metricsSnapshot() {
        synchronized (entries) {
            return metrics.snapshot(entries.size());
        }
    }

    private boolean validBook(int id, byte[] body) {
        try {
            JsonNode book = reader.readTree(body);
            if (book == null || !book.isObject()) {
                return false;
            }
            JsonNode title = book.path("title");
            JsonNode quantity = book.path("quantity");
            JsonNode price = book.path("price");
            JsonNode responseId = book.path("id");
            return title.isTextual() && !title.stringValue().isBlank()
                    && quantity.isIntegralNumber() && quantity.canConvertToInt() && quantity.intValue() >= 0
                    && price.isNumber() && Double.isFinite(price.doubleValue()) && price.doubleValue() >= 0
                    && (responseId.isMissingNode() || (responseId.isIntegralNumber()
                    && responseId.canConvertToInt() && responseId.intValue() == id));
        } catch (JacksonException ex) {
            return false;
        }
    }

    private static void requirePositiveId(int id) {
        if (id <= 0) {
            throw new IllegalArgumentException("Book identifier must be positive");
        }
    }

    private record Entry(MediaType contentType, byte[] body) {
    }
}
