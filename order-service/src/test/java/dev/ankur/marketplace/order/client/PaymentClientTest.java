package dev.ankur.marketplace.order.client;

import com.sun.net.httpserver.HttpServer;
import io.github.resilience4j.circuitbreaker.CircuitBreaker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Exercises the circuit breaker against a stub HTTP server. */
class PaymentClientTest {

    private HttpServer server;
    private final AtomicInteger hits = new AtomicInteger();
    private volatile int statusToReturn = 200;
    private volatile long delayMs = 0;
    private PaymentClient client;

    @BeforeEach
    void start() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/payments", ex -> {
            hits.incrementAndGet();
            try { Thread.sleep(delayMs); } catch (InterruptedException ignored) { }
            byte[] body = "{}".getBytes();
            ex.sendResponseHeaders(statusToReturn, body.length);
            ex.getResponseBody().write(body);
            ex.close();
        });
        server.start();
        client = new PaymentClient("http://127.0.0.1:" + server.getAddress().getPort(),
                Duration.ofMillis(300), PaymentClient.defaultBreakerConfig());
    }

    @AfterEach
    void stop() {
        server.stop(0);
    }

    @Test
    void capturedAndDeclined() {
        assertThat(client.charge("a", 100)).isEqualTo(PaymentClient.Outcome.CAPTURED);
        statusToReturn = 402;
        assertThat(client.charge("b", 100)).isEqualTo(PaymentClient.Outcome.DECLINED);
    }

    @Test
    void declinesDoNotOpenTheCircuit() {
        statusToReturn = 402;
        for (int i = 0; i < 30; i++) client.charge("d" + i, 100);
        assertThat(client.circuitState()).isEqualTo(CircuitBreaker.State.CLOSED);
    }

    @Test
    void repeatedProviderErrorsOpenTheCircuitAndStopCallingTheProvider() {
        statusToReturn = 503;
        for (int i = 0; i < 10; i++) {
            assertThat(client.charge("e" + i, 100)).isEqualTo(PaymentClient.Outcome.PROVIDER_ERROR);
        }
        assertThat(client.circuitState()).isEqualTo(CircuitBreaker.State.OPEN);

        int before = hits.get();
        long start = System.nanoTime();
        for (int i = 0; i < 100; i++) {
            assertThat(client.charge("f" + i, 100)).isEqualTo(PaymentClient.Outcome.CIRCUIT_OPEN);
        }
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        assertThat(hits.get()).isEqualTo(before);   // provider not called at all
        assertThat(elapsedMs).isLessThan(200);       // 100 rejections without waiting on the network
    }

    @Test
    void timeoutsCountAsFailures() {
        delayMs = 600; // longer than the 300 ms client timeout
        assertThat(client.charge("t", 100)).isEqualTo(PaymentClient.Outcome.PROVIDER_ERROR);
    }
}
