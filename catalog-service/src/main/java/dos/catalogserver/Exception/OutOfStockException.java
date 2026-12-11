package dos.catalogserver.Exception;

public class OutOfStockException extends RuntimeException {
    public OutOfStockException() {
        super("Item out of stock");
    }
}
