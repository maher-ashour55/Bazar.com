
package dos.project.Client;

public class OutOfStockException extends RuntimeException {

    public OutOfStockException(int id) {
        super("Item out of stock: " + id);
    }
}
