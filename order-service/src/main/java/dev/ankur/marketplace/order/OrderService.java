package dev.ankur.marketplace.order;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import dev.ankur.marketplace.ledger.LedgerUnavailableException;
import dev.ankur.marketplace.order.client.CatalogClient;
import dev.ankur.marketplace.order.client.PaymentClient;
import dev.ankur.marketplace.order.domain.*;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * Checkout as a small saga: reserve stock on the Raft ledger, charge the payment provider, then
 * commit the reservation. Each failure path undoes the steps before it.
 *
 * <pre>
 *   PENDING --reserve fails (no stock)--> REJECTED_OUT_OF_STOCK
 *   PENDING --reserve ok, pay fails-----> release --> PAYMENT_FAILED
 *   PENDING --reserve ok, pay ok--------> commit ok --> CONFIRMED
 *                                         commit unanswered --> PAID_PENDING_COMMIT (reconciler retries)
 * </pre>
 *
 * <p>Remote calls happen outside database transactions. Every status change and its outbox event
 * are written together in one short transaction that row-locks the order, so this request and the
 * {@link dev.ankur.marketplace.order.jobs.Reconciler} can never both finalize the same order.
 */
@Service
public class OrderService {

    private static final Logger log = LoggerFactory.getLogger(OrderService.class);

    public record PlaceResult(Order order, boolean replayed) {}

    public static class UnknownProductException extends RuntimeException {
        public UnknownProductException(String sku) { super("Unknown product " + sku); }
    }

    private final OrderRepository orders;
    private final OutboxRepository outbox;
    private final LedgerClient ledger;
    private final PaymentClient payments;
    private final CatalogClient catalog;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final Clock clock;
    private final MeterRegistry meters;

    public OrderService(OrderRepository orders, OutboxRepository outbox, LedgerClient ledger,
                        PaymentClient payments, CatalogClient catalog, TransactionTemplate tx,
                        ObjectMapper json, Clock clock, MeterRegistry meters) {
        this.meters = meters;
        this.orders = orders;
        this.outbox = outbox;
        this.ledger = ledger;
        this.payments = payments;
        this.catalog = catalog;
        this.tx = tx;
        this.json = json;
        this.clock = clock;
    }

    /** Times one checkout step; exposed at /actuator/metrics/checkout.step?tag=step:NAME. */
    private <T> T timed(String step, java.util.function.Supplier<T> body) {
        return Timer.builder("checkout.step").tag("step", step).register(meters).record(body);
    }

    public PlaceResult place(String idempotencyKey, String sku, int qty) {
        var existing = orders.findByIdempotencyKey(idempotencyKey);
        if (existing.isPresent()) return new PlaceResult(existing.get(), true);

        CatalogClient.Product product = timed("catalog", () -> catalog.find(sku)).orElseThrow(() -> new UnknownProductException(sku));
        Order order = new Order(UUID.randomUUID().toString(), idempotencyKey, sku, qty,
                product.priceCents() * qty, clock.instant());
        try {
            timed("insert", () -> tx.execute(s -> orders.saveAndFlush(order)));
        } catch (DataIntegrityViolationException e) {
            // Same key sent twice at the same moment: the other request won the insert.
            return new PlaceResult(orders.findByIdempotencyKey(idempotencyKey).orElseThrow(), true);
        }
        String id = order.getId();

        // 1. Reserve stock. Acknowledged only after a majority of ledger nodes have it on disk.
        LedgerResponse reserved;
        try {
            reserved = timed("reserve", () -> ledger.reserve(id, sku, qty));
        } catch (LedgerUnavailableException e) {
            log.warn("Ledger unavailable reserving {}: {}", id, e.getMessage());
            return new PlaceResult(releaseAndFinish(id, OrderStatus.FAILED, "inventory ledger unavailable"), false);
        }
        if (!reserved.isOk()) {
            OrderStatus status = reserved.code() == LedgerResponse.Code.INSUFFICIENT_STOCK
                    ? OrderStatus.REJECTED_OUT_OF_STOCK : OrderStatus.FAILED;
            return new PlaceResult(finish(id, status, reserved.code().name()), false);
        }

        // 2. Charge. Fails fast when the payment circuit is open.
        PaymentClient.Outcome paid = timed("charge", () -> payments.charge(id, order.getAmountCents()));
        switch (paid) {
            case CAPTURED -> { }
            case DECLINED -> {
                return new PlaceResult(releaseAndFinish(id, OrderStatus.PAYMENT_FAILED, "payment declined"), false);
            }
            case PROVIDER_ERROR -> {
                payments.voidCharge(id); // outcome unknown after a timeout: make sure nothing stays charged
                return new PlaceResult(releaseAndFinish(id, OrderStatus.PAYMENT_FAILED, "payment provider error"), false);
            }
            case CIRCUIT_OPEN -> {
                return new PlaceResult(releaseAndFinish(id, OrderStatus.PAYMENT_FAILED, "payment provider unavailable"), false);
            }
        }

        // 3. Commit the reservation.
        try {
            LedgerResponse committed = timed("commit", () -> ledger.commit(id));
            if (committed.isOk()) return new PlaceResult(timed("finish", () -> finish(id, OrderStatus.CONFIRMED, null)), false);
            // The reconciler released this reservation because we were too slow. Refund.
            payments.voidCharge(id);
            return new PlaceResult(finish(id, OrderStatus.FAILED, "reservation " + committed.code()), false);
        } catch (LedgerUnavailableException e) {
            log.warn("Ledger unavailable committing {}: {}", id, e.getMessage());
            return new PlaceResult(finish(id, OrderStatus.PAID_PENDING_COMMIT, "commit pending"), false);
        }
    }

    /**
     * Releases the reservation, then records the final status. If the ledger cannot be reached,
     * the order stays PENDING and the reconciler releases it later, so stock is never stranded.
     */
    public Order releaseAndFinish(String id, OrderStatus status, String reason) {
        try {
            LedgerResponse r = ledger.release(id);
            if (r.code() == LedgerResponse.Code.ALREADY_COMMITTED) {
                return finish(id, OrderStatus.CONFIRMED, null);
            }
        } catch (LedgerUnavailableException e) {
            return finish(id, OrderStatus.PENDING, "release pending: " + reason);
        }
        return finish(id, status, reason);
    }

    /** Applies a status change plus its outbox event, unless the order is already final. */
    public Order finish(String id, OrderStatus status, String reason) {
        return tx.execute(s -> {
            Order o = orders.findLockedById(id).orElseThrow();
            if (o.getStatus().isFinal()) return o;
            o.transition(status, reason, clock.instant());
            if (status.isFinal()) outbox.save(event(o));
            return o;
        });
    }

    private OutboxEvent event(Order o) {
        String eventId = UUID.randomUUID().toString();
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId);
        payload.put("type", "ORDER_" + o.getStatus());
        payload.put("orderId", o.getId());
        payload.put("sku", o.getSku());
        payload.put("qty", o.getQty());
        payload.put("amountCents", o.getAmountCents());
        payload.put("at", o.getUpdatedAt().toString());
        try {
            return new OutboxEvent(eventId, o.getId(), "ORDER_" + o.getStatus(),
                    json.writeValueAsString(payload), clock.instant());
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }
}
