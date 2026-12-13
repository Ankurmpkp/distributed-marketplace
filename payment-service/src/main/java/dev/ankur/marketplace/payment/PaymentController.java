package dev.ankur.marketplace.payment;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicReference;

/**
 * A stand-in for an external payment provider.
 *
 * <p>Charges are idempotent by order id: charging the same order twice returns the first result,
 * which is what lets the order service retry safely after a timeout.
 */
@RestController
public class PaymentController {

    public enum Status { CAPTURED, DECLINED, VOIDED }

    public record ChargeRequest(@NotBlank String orderId, @Min(1) long amountCents) {}

    public record Payment(String orderId, long amountCents, Status status, Instant at) {}

    private final Map<String, Payment> payments = new ConcurrentHashMap<>();
    private final AtomicReference<FaultConfig> faults;
    private final long declineAboveCents;

    public PaymentController(@Value("${payment.latency-ms:20}") long latencyMs,
                             @Value("${payment.failure-rate:0.0}") double failureRate,
                             @Value("${payment.decline-above-cents:1000000}") long declineAboveCents) {
        this.faults = new AtomicReference<>(new FaultConfig(latencyMs, failureRate, false));
        this.declineAboveCents = declineAboveCents;
    }

    @PostMapping("/payments")
    public ResponseEntity<Payment> charge(@Valid @RequestBody ChargeRequest req) throws InterruptedException {
        FaultConfig f = faults.get();
        if (f.down()) return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        if (f.latencyMs() > 0) Thread.sleep(f.latencyMs());

        Payment existing = payments.get(req.orderId());
        if (existing != null) return ResponseEntity.ok(existing);

        if (ThreadLocalRandom.current().nextDouble() < f.failureRate()) {
            // Provider-side error: nothing recorded, caller may retry.
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).build();
        }
        Status status = req.amountCents() > declineAboveCents ? Status.DECLINED : Status.CAPTURED;
        Payment p = payments.computeIfAbsent(req.orderId(),
                id -> new Payment(id, req.amountCents(), status, Instant.now()));
        return p.status() == Status.DECLINED
                ? ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED).body(p)
                : ResponseEntity.ok(p);
    }

    /** Cancels a charge whose outcome the order service could not confirm (e.g. after a timeout). */
    @PostMapping("/payments/{orderId}/void")
    public ResponseEntity<Payment> voidPayment(@PathVariable String orderId) {
        Payment voided = payments.computeIfPresent(orderId,
                (id, p) -> p.status() == Status.CAPTURED ? new Payment(id, p.amountCents(), Status.VOIDED, Instant.now()) : p);
        if (voided == null) {
            // Never charged: record a void so a late charge for this order is refused.
            voided = payments.computeIfAbsent(orderId, id -> new Payment(id, 0, Status.VOIDED, Instant.now()));
        }
        return ResponseEntity.ok(voided);
    }

    @GetMapping("/payments/{orderId}")
    public ResponseEntity<Payment> get(@PathVariable String orderId) {
        Payment p = payments.get(orderId);
        return p == null ? ResponseEntity.notFound().build() : ResponseEntity.ok(p);
    }

    @GetMapping("/admin/faults")
    public FaultConfig faults() {
        return faults.get();
    }

    @PutMapping("/admin/faults")
    public FaultConfig setFaults(@RequestBody FaultConfig config) {
        faults.set(config);
        return config;
    }
}
