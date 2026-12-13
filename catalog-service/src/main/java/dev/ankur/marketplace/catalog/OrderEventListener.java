package dev.ankur.marketplace.catalog;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.ankur.marketplace.catalog.domain.ItemRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.cache.CacheManager;
import org.springframework.kafka.annotation.KafkaListener;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Keeps each item's sold count up to date from order events. Events can arrive more than once,
 * so each event id is recorded in the same transaction as the update and repeats are skipped.
 */
@Component
public class OrderEventListener {

    private static final Logger log = LoggerFactory.getLogger(OrderEventListener.class);

    private final ItemRepository items;
    private final ObjectMapper json;
    private final CacheManager caches;

    public OrderEventListener(ItemRepository items, ObjectMapper json, CacheManager caches) {
        this.items = items;
        this.json = json;
        this.caches = caches;
    }

    @KafkaListener(topics = "${marketplace.order-events-topic}")
    @Transactional
    public void onEvent(String payload) throws Exception {
        JsonNode e = json.readTree(payload);
        if (!"ORDER_CONFIRMED".equals(e.path("type").asText())) return;
        if (items.markProcessed(e.path("eventId").asText()) == 0) {
            log.debug("Duplicate event {}", e.path("eventId").asText());
            return;
        }
        String sku = e.path("sku").asText();
        items.addSold(sku, e.path("qty").asLong());
        var cache = caches.getCache(ItemService.ITEM_CACHE);
        if (cache != null) cache.evict(sku);
    }
}
