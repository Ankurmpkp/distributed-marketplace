package dev.ankur.marketplace.catalog.domain;

import jakarta.persistence.*;

import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;

@Entity
@Table(name = "item")
public class Item {

    @Id
    private String sku;

    @Column(name = "seller_id", nullable = false)
    private Long sellerId;

    @Column(nullable = false)
    private String name;

    @Column(nullable = false)
    private String category;

    @Enumerated(EnumType.STRING)
    @Column(name = "item_condition", nullable = false)
    private Condition condition;

    @Column(name = "price_cents", nullable = false)
    private long priceCents;

    @Column(name = "sold_count", nullable = false)
    private long soldCount;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    @ElementCollection(fetch = FetchType.EAGER)
    @CollectionTable(name = "item_keyword", joinColumns = @JoinColumn(name = "sku"))
    @Column(name = "keyword")
    private Set<String> keywords = new LinkedHashSet<>();

    protected Item() {}

    public Item(String sku, Long sellerId, String name, String category, Condition condition,
                long priceCents, Set<String> keywords, Instant now) {
        this.sku = sku;
        this.sellerId = sellerId;
        this.name = name;
        this.category = category;
        this.condition = condition;
        this.priceCents = priceCents;
        this.keywords = new LinkedHashSet<>(keywords);
        this.createdAt = now;
    }

    public void setPriceCents(long priceCents) { this.priceCents = priceCents; }

    public String getSku() { return sku; }
    public Long getSellerId() { return sellerId; }
    public String getName() { return name; }
    public String getCategory() { return category; }
    public Condition getCondition() { return condition; }
    public long getPriceCents() { return priceCents; }
    public long getSoldCount() { return soldCount; }
    public Set<String> getKeywords() { return keywords; }
}
