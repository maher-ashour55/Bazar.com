package dos.catalogserver;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class CatalogServerApplication {

    public static void main(String[] args) {
        SpringApplication.run(CatalogServerApplication.class, args);
    }

}
