package dos.catalogserver.Exception;

import java.util.UUID;

import org.springframework.http.HttpStatus;

public class CatalogFailure extends RuntimeException {
    private final HttpStatus status;
    private final String code;
    private final UUID key;

    public CatalogFailure(HttpStatus status, String code, String message, UUID key) {
        super(message);
        this.status = status;
        this.code = code;
        this.key = key;
    }

    public static CatalogFailure unavailable(String message) {
        return new CatalogFailure(HttpStatus.SERVICE_UNAVAILABLE, "CATALOG_UNAVAILABLE", message, null);
    }

    public static CatalogFailure pending(UUID key, boolean timeout) {
        return new CatalogFailure(timeout ? HttpStatus.GATEWAY_TIMEOUT : HttpStatus.SERVICE_UNAVAILABLE,
                "WRITE_PENDING", "Catalog write requires reconciliation", key);
    }

    public static CatalogFailure conflict(UUID key, String message) {
        return new CatalogFailure(HttpStatus.CONFLICT, "KEY_CONFLICT", message, key);
    }

    public HttpStatus status() { return status; }
    public String code() { return code; }
    public UUID key() { return key; }
}
