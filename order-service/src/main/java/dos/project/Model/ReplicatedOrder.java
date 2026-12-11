package dos.project.Model;

import java.time.Instant;
import java.util.UUID;

public record ReplicatedOrder(UUID orderId, Integer bookId, String title, Instant purchasedAt) {
    public boolean valid() {
        return orderId != null && bookId != null && bookId > 0 && title != null && !title.isBlank()
                && purchasedAt != null;
    }
}
