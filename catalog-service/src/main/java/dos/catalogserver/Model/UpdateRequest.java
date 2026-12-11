package dos.catalogserver.Model;

import tools.jackson.databind.JsonNode;

public record UpdateRequest(Integer quantity, Double price) {
    public UpdateRequest {
        if (quantity == null && price == null) {
            throw new IllegalArgumentException("At least one of quantity or price must be provided");
        }
        if (quantity != null && quantity < 0) {
            throw new IllegalArgumentException("Quantity must be a nonnegative integer");
        }
        if (price != null) {
            if (!Double.isFinite(price) || price < 0) {
                throw new IllegalArgumentException("Price must be a finite nonnegative number");
            }
            if (price == 0) {
                price = 0.0;
            }
        }
    }

    public static UpdateRequest from(JsonNode body) {
        if (!body.isObject() || body.size() != (body.has("quantity") ? 1 : 0) + (body.has("price") ? 1 : 0)) {
            throw new IllegalArgumentException("Expected an object with quantity or price");
        }
        var quantity = body.path("quantity");
        var price = body.path("price");
        boolean hasQuantity = !quantity.isNull() && !quantity.isMissingNode();
        boolean hasPrice = !price.isNull() && !price.isMissingNode();
        if (hasQuantity && (!quantity.isIntegralNumber() || !quantity.canConvertToInt())) {
            throw new IllegalArgumentException("Quantity must be a nonnegative integer");
        }
        return new UpdateRequest(hasQuantity ? quantity.intValue() : null, hasPrice ? parsePrice(price) : null);
    }

    public static double parsePrice(JsonNode price) {
        if (!price.isNumber() || price.decimalValue().signum() < 0) {
            throw new IllegalArgumentException("Price must be a finite nonnegative number");
        }
        return price.decimalValue().doubleValue();
    }
}
