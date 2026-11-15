
package dos.project.Client;

import dos.project.Model.CatalogBookInfo;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatusCode;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;

@Component
public class CatalogClient {

    private final RestClient restClient;

    public CatalogClient(
            @Value("${catalog.base-url}") String catalogBaseUrl) {

        this.restClient = RestClient.builder()
                .baseUrl(catalogBaseUrl)
                .build();
    }

    public CatalogBookInfo getInfo(int id) {
        try {
            return restClient.get()
                    .uri("/api/catalog/info/{id}", id)
                    .retrieve()
                    .onStatus(status -> status.value() == 404,
                            (req, res) -> {
                                throw new BookNotFoundException(id);
                            })
                    .body(CatalogBookInfo.class);

        } catch (BookNotFoundException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw new CatalogServiceException(
                    "Catalog service unavailable", ex);
        }
    }

    // Atomically decrement stock by one.
    public CatalogBookInfo decrementStock(int id) {
        try {
            return restClient.post()
                    .uri("/api/catalog/decrement/{id}", id)
                    .retrieve()
                    .onStatus(status -> status.value() == 404,
                            (req, res) -> {
                                throw new BookNotFoundException(id);
                            })
                    .onStatus(status -> status.value() == 409,
                            (req, res) -> {
                                throw new OutOfStockException(id);
                            })
                    .onStatus(HttpStatusCode::is5xxServerError,
                            (req, res) -> {
                                throw new CatalogServiceException(
                                        "Catalog service error");
                            })
                    .body(CatalogBookInfo.class);

        } catch (BookNotFoundException | OutOfStockException
                 | CatalogServiceException ex) {
            throw ex;
        } catch (RestClientException ex) {
            throw new CatalogServiceException(
                    "Catalog service unavailable", ex);
        }
    }
}
