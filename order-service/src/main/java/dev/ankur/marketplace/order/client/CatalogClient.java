package dev.ankur.marketplace.order.client;

import dev.ankur.marketplace.order.MarketplaceProperties;
import org.springframework.http.HttpStatusCode;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Optional;

/** Looks up item prices. The catalog serves them from a Redis cache. */
@Component
public class CatalogClient {

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    public record Product(String sku, String name, long priceCents) {}

    private final RestClient http;

    public CatalogClient(MarketplaceProperties props) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build());
        factory.setReadTimeout(Duration.ofSeconds(2));
        this.http = RestClient.builder().baseUrl(props.catalogUrl()).requestFactory(factory).build();
    }

    public Optional<Product> find(String sku) {
        return Optional.ofNullable(http.get().uri("/items/{sku}", sku)
                .retrieve()
                .onStatus(s -> s.value() == 404, (req, res) -> { })
                .body(Product.class))
                .filter(p -> p.sku() != null);
    }
}
