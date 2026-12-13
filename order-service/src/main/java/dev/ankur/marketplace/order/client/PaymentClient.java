package dev.ankur.marketplace.order.client;

import dev.ankur.marketplace.order.MarketplaceProperties;
import io.github.resilience4j.circuitbreaker.CallNotPermittedException;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import io.github.resilience4j.circuitbreaker.CircuitBreakerConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.util.Map;

/**
 * Calls the payment provider behind a circuit breaker.
 *
 * <p>When the provider keeps failing or is slow, the breaker opens and checkout fails in
 * microseconds instead of every request waiting for a timeout. That keeps request threads free
 * and lets the order service release reserved stock straight away.
 */
@Component
public class PaymentClient {

    private static final Logger log = LoggerFactory.getLogger(PaymentClient.class);

    public enum Outcome { CAPTURED, DECLINED, PROVIDER_ERROR, CIRCUIT_OPEN }

    /** Thrown inside the breaker so that it counts as a failure. */
    static class ProviderException extends RuntimeException {
        ProviderException(String msg, Throwable cause) { super(msg, cause); }
    }

    private final RestClient http;
    private final CircuitBreaker breaker;

    @org.springframework.beans.factory.annotation.Autowired
    public PaymentClient(MarketplaceProperties props) {
        this(props.paymentUrl(), Duration.ofMillis(props.paymentTimeoutMs()), defaultBreakerConfig());
    }

    PaymentClient(String baseUrl, Duration timeout, CircuitBreakerConfig config) {
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(
                HttpClient.newBuilder().connectTimeout(Duration.ofMillis(500)).build());
        factory.setReadTimeout(timeout);
        this.http = RestClient.builder().baseUrl(baseUrl).requestFactory(factory).build();
        this.breaker = CircuitBreaker.of("payment", config);
        breaker.getEventPublisher().onStateTransition(e -> log.warn("Payment circuit {}", e.getStateTransition()));
    }

    static CircuitBreakerConfig defaultBreakerConfig() {
        return CircuitBreakerConfig.custom()
                .slidingWindowType(CircuitBreakerConfig.SlidingWindowType.COUNT_BASED)
                .slidingWindowSize(20)
                .minimumNumberOfCalls(10)
                .failureRateThreshold(50)
                .slowCallDurationThreshold(Duration.ofSeconds(1))
                .slowCallRateThreshold(80)
                .waitDurationInOpenState(Duration.ofSeconds(5))
                .permittedNumberOfCallsInHalfOpenState(5)
                .recordExceptions(ProviderException.class)
                .build();
    }

    public Outcome charge(String orderId, long amountCents) {
        try {
            return breaker.executeSupplier(() -> doCharge(orderId, amountCents));
        } catch (CallNotPermittedException e) {
            return Outcome.CIRCUIT_OPEN;
        } catch (ProviderException e) {
            return Outcome.PROVIDER_ERROR;
        }
    }

    private Outcome doCharge(String orderId, long amountCents) {
        try {
            return http.post().uri("/payments")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("orderId", orderId, "amountCents", amountCents))
                    .exchange((req, res) -> {
                        int code = res.getStatusCode().value();
                        if (code == 200) return Outcome.CAPTURED;
                        if (code == 402) return Outcome.DECLINED; // a business answer, not a provider fault
                        throw new ProviderException("payment provider returned " + code, null);
                    });
        } catch (ProviderException e) {
            throw e;
        } catch (RuntimeException e) {
            // Timeouts and connection errors.
            throw new ProviderException("payment provider unreachable", e);
        }
    }

    /** Best-effort void for a charge whose outcome is unknown. Idempotent on the provider side. */
    public void voidCharge(String orderId) {
        try {
            http.post().uri("/payments/{id}/void", orderId).retrieve().toBodilessEntity();
        } catch (RuntimeException e) {
            log.warn("Could not void payment for {}: {}", orderId, e.getMessage());
        }
    }

    public CircuitBreaker.State circuitState() {
        return breaker.getState();
    }
}
