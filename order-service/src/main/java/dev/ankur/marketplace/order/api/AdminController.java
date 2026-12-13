package dev.ankur.marketplace.order.api;

import dev.ankur.marketplace.ledger.InventoryState;
import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import dev.ankur.marketplace.order.client.PaymentClient;
import dev.ankur.marketplace.order.domain.OrderRepository;
import dev.ankur.marketplace.order.domain.OrderStatus;
import dev.ankur.marketplace.order.domain.OutboxRepository;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Read-only endpoints used by the load test's verification step and for debugging. */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final OrderRepository orders;
    private final OutboxRepository outbox;
    private final LedgerClient ledger;
    private final PaymentClient payments;

    public AdminController(OrderRepository orders, OutboxRepository outbox, LedgerClient ledger, PaymentClient payments) {
        this.orders = orders;
        this.outbox = outbox;
        this.ledger = ledger;
        this.payments = payments;
    }

    /** Compares what the order database says was sold with what the Raft ledger says. */
    @GetMapping("/audit/{sku}")
    public Map<String, Object> audit(@PathVariable String sku, @RequestParam(defaultValue = "false") boolean ids) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sku", sku);
        List<String> confirmed = orders.findIdsBySkuAndStatus(sku, OrderStatus.CONFIRMED);
        out.put("confirmedOrders", confirmed.size());
        out.put("confirmedQty", orders.sumQtyBySkuAndStatus(sku, OrderStatus.CONFIRMED));
        Map<String, Long> byStatus = new LinkedHashMap<>();
        for (OrderStatus s : OrderStatus.values()) {
            byStatus.put(s.name(), (long) orders.findIdsBySkuAndStatus(sku, s).size());
        }
        out.put("ordersByStatus", byStatus);
        LedgerResponse stats = ledger.stats(sku);
        if (stats.isOk()) {
            InventoryState.SkuStats s = stats.stats();
            out.put("ledger", Map.of("total", s.total(), "available", s.available(),
                    "reserved", s.reserved(), "committed", s.committed()));
        }
        out.put("outboxUnpublished", outbox.countByPublishedAtIsNull());
        if (ids) out.put("confirmedIds", confirmed);
        return out;
    }

    @GetMapping("/circuit")
    public Map<String, String> circuit() {
        return Map.of("payment", payments.circuitState().name());
    }
}
