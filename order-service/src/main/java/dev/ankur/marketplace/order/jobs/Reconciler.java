package dev.ankur.marketplace.order.jobs;

import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import dev.ankur.marketplace.ledger.LedgerUnavailableException;
import dev.ankur.marketplace.order.MarketplaceProperties;
import dev.ankur.marketplace.order.OrderService;
import dev.ankur.marketplace.order.client.PaymentClient;
import dev.ankur.marketplace.order.domain.Order;
import dev.ankur.marketplace.order.domain.OrderRepository;
import dev.ankur.marketplace.order.domain.OrderStatus;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;

/**
 * Finishes orders that a crash or an outage left half done.
 *
 * <ul>
 *   <li>PENDING for too long: the request died somewhere between reserve and commit. Release the
 *       reservation (or find it was committed) and void any charge.</li>
 *   <li>PAID_PENDING_COMMIT: payment went through but the ledger did not answer the commit.
 *       Retry the commit until it is acknowledged.</li>
 * </ul>
 */
@Component
public class Reconciler {

    private static final Logger log = LoggerFactory.getLogger(Reconciler.class);

    private final OrderRepository orders;
    private final OrderService service;
    private final LedgerClient ledger;
    private final PaymentClient payments;
    private final MarketplaceProperties props;
    private final Clock clock;

    public Reconciler(OrderRepository orders, OrderService service, LedgerClient ledger, PaymentClient payments,
                      MarketplaceProperties props, Clock clock) {
        this.orders = orders;
        this.service = service;
        this.ledger = ledger;
        this.payments = payments;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 5000)
    public void run() {
        reconcileStuckPending();
        retryPendingCommits();
    }

    public void reconcileStuckPending() {
        var cutoff = clock.instant().minus(Duration.ofSeconds(props.stuckOrderSeconds()));
        for (Order o : orders.findTop100ByStatusAndUpdatedAtBefore(OrderStatus.PENDING, cutoff)) {
            try {
                LedgerResponse r = ledger.release(o.getId());
                if (r.code() == LedgerResponse.Code.ALREADY_COMMITTED) {
                    service.finish(o.getId(), OrderStatus.CONFIRMED, null);
                } else {
                    payments.voidCharge(o.getId());
                    service.finish(o.getId(), OrderStatus.FAILED, "abandoned, reservation released");
                }
            } catch (LedgerUnavailableException e) {
                log.warn("Ledger still unavailable for {}", o.getId());
                return;
            }
        }
    }

    public void retryPendingCommits() {
        for (Order o : orders.findTop100ByStatus(OrderStatus.PAID_PENDING_COMMIT)) {
            try {
                LedgerResponse r = ledger.commit(o.getId());
                if (r.isOk()) {
                    service.finish(o.getId(), OrderStatus.CONFIRMED, null);
                } else {
                    payments.voidCharge(o.getId());
                    service.finish(o.getId(), OrderStatus.FAILED, "reservation " + r.code());
                }
            } catch (LedgerUnavailableException e) {
                log.warn("Ledger still unavailable for {}", o.getId());
                return;
            }
        }
    }
}
