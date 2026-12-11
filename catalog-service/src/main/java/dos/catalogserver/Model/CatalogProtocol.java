package dos.catalogserver.Model;

import java.util.UUID;
import java.util.List;

import tools.jackson.databind.JsonNode;

public final class CatalogProtocol {
    public static final String KEY = "Idempotency-Key";
    public static final String FORWARDED = "X-Catalog-Forwarded";
    public static final String VERSION = "X-Catalog-Version";

    private CatalogProtocol() { }

    public static UUID uuid(String value) {
        UUID id = UUID.fromString(value);
        if (!id.toString().equalsIgnoreCase(value)) {
            throw new IllegalArgumentException("Expected a UUID operation identifier");
        }
        return id;
    }

    public record Mutation(UUID key, int bookId, UpdateRequest update) {
        public Mutation {
            requireBookId(bookId);
        }
    }

    public record Apply(int bookId, long baseVersion, long version, double price, int quantity) {
        public Apply {
            requireBookId(bookId);
            if (baseVersion < 0 || baseVersion == Long.MAX_VALUE || version != baseVersion + 1) {
                throw new IllegalArgumentException("Invalid Catalog version transition");
            }
            new UpdateRequest(quantity, price);
        }

        public static Apply from(JsonNode body) {
            var book = body.path("bookId");
            var base = body.path("baseVersion");
            var next = body.path("version");
            var price = body.path("price");
            var quantity = body.path("quantity");
            if (!body.isObject() || body.size() != 5 || !book.isIntegralNumber() || !book.canConvertToInt()
                    || !base.isIntegralNumber() || !base.canConvertToLong()
                    || !next.isIntegralNumber() || !next.canConvertToLong() || !price.isNumber()
                    || !quantity.isIntegralNumber() || !quantity.canConvertToInt()) {
                throw new IllegalArgumentException("Invalid Catalog replication snapshot");
            }
            return new Apply(book.intValue(), base.longValue(), next.longValue(), UpdateRequest.parsePrice(price),
                    quantity.intValue());
        }
    }

    public record Ack(UUID operationId, String state) { }

    public record ReadState(long version) { }

    public record Epoch(UUID epoch) { }

    public record Registration(UUID expectedEpoch, UUID epoch) {
        public static Registration from(JsonNode body) {
            var expected = body.path("expectedEpoch");
            if (!body.isObject() || body.size() != 2 || (!expected.isNull() && !expected.isTextual())
                    || !body.path("epoch").isTextual()) {
                throw new IllegalArgumentException("Invalid Catalog cache session registration");
            }
            return new Registration(expected.isNull() ? null : uuid(expected.stringValue()),
                    uuid(body.path("epoch").stringValue()));
        }
    }

    public record Fence(int id, UUID operationId, long baseVersion) { }
    public record CacheSession(UUID epoch, List<Fence> pending) { }
    public record Invalidation(UUID operationId, UUID epoch, long baseVersion) { }
    public record Completion(UUID operationId, UUID epoch, String outcome, long version) { }
    public record CacheAck(UUID operationId, UUID epoch, String state) { }

    public static void requireBookId(int id) {
        if (id <= 0) {
            throw new IllegalArgumentException("Book ID must be positive");
        }
    }
}
