package dev.ankur.marketplace.catalog;

import dev.ankur.marketplace.catalog.domain.*;
import dev.ankur.marketplace.ledger.InventoryState;
import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import org.springframework.cache.annotation.CacheEvict;
import org.springframework.cache.annotation.Cacheable;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Clock;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
public class ItemService {

    public static final String ITEM_CACHE = "items";

    public static class NotFoundException extends RuntimeException {
        public NotFoundException(String what) { super(what + " not found"); }
    }

    public record NewItem(Long sellerId, String name, String category, Condition condition,
                          long priceCents, Set<String> keywords, long quantity) {}

    private final ItemRepository items;
    private final SellerRepository sellers;
    private final LedgerClient ledger;
    private final Clock clock = Clock.systemUTC();

    public ItemService(ItemRepository items, SellerRepository sellers, LedgerClient ledger) {
        this.items = items;
        this.sellers = sellers;
        this.ledger = ledger;
    }

    /**
     * Lists an item. Stock lives only on the Raft ledger, never in this database, so there is
     * one source of truth for how many units can be sold.
     */
    @Transactional
    public ItemView create(NewItem req) {
        if (!sellers.existsById(req.sellerId())) throw new NotFoundException("Seller " + req.sellerId());
        String sku = "itm-" + UUID.randomUUID().toString().substring(0, 12);
        Set<String> keywords = req.keywords() == null ? Set.of() : req.keywords().stream()
                .map(k -> k.trim().toLowerCase(Locale.ROOT)).filter(k -> !k.isEmpty())
                .collect(Collectors.toSet());
        Item item = items.save(new Item(sku, req.sellerId(), req.name(), req.category(), req.condition(),
                req.priceCents(), keywords, clock.instant()));
        // If this call fails the transaction rolls back; a retry creates a fresh SKU.
        LedgerResponse r = ledger.createSku(sku, req.quantity());
        if (!r.isOk()) throw new IllegalStateException("Ledger refused SKU: " + r.code());
        return ItemView.of(item);
    }

    @Cacheable(ITEM_CACHE)
    @Transactional(readOnly = true)
    public ItemView get(String sku) {
        return items.findById(sku).map(ItemView::of).orElseThrow(() -> new NotFoundException("Item " + sku));
    }

    @CacheEvict(value = ITEM_CACHE, key = "#sku")
    @Transactional
    public ItemView changePrice(String sku, long priceCents) {
        Item item = items.findById(sku).orElseThrow(() -> new NotFoundException("Item " + sku));
        item.setPriceCents(priceCents);
        return ItemView.of(item);
    }

    @Transactional(readOnly = true)
    public Page<ItemView> search(String keyword, String category, Pageable page) {
        String k = keyword == null || keyword.isBlank() ? null : keyword.trim().toLowerCase(Locale.ROOT);
        String c = category == null || category.isBlank() ? null : category;
        return items.search(k, c, page).map(ItemView::of);
    }

    @Transactional(readOnly = true)
    public Page<ItemView> bySeller(Long sellerId, Pageable page) {
        return items.findBySellerId(sellerId, page).map(ItemView::of);
    }

    /** Live stock from the ledger (a linearizable read on the Raft leader). Not cached. */
    public InventoryState.SkuStats availability(String sku) {
        LedgerResponse r = ledger.stats(sku);
        if (!r.isOk()) throw new NotFoundException("Item " + sku);
        return r.stats();
    }

    public InventoryState.SkuStats addStock(String sku, long qty) {
        LedgerResponse r = ledger.addStock(sku, qty);
        if (!r.isOk()) throw new NotFoundException("Item " + sku);
        return availability(sku);
    }
}
