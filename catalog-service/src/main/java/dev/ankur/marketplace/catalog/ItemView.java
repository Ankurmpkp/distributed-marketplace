package dev.ankur.marketplace.catalog;

import dev.ankur.marketplace.catalog.domain.Item;

import java.util.List;

/** What the catalog returns for an item. This is also the value stored in the Redis cache. */
public record ItemView(String sku, Long sellerId, String name, String category, String condition,
                       long priceCents, List<String> keywords, long soldCount) {

    public static ItemView of(Item i) {
        return new ItemView(i.getSku(), i.getSellerId(), i.getName(), i.getCategory(), i.getCondition().name(),
                i.getPriceCents(), i.getKeywords().stream().sorted().toList(), i.getSoldCount());
    }
}
