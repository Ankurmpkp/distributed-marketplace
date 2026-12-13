package dev.ankur.marketplace.catalog.domain;

import jakarta.persistence.*;

import java.time.Instant;

@Entity
@Table(name = "seller")
public class Seller {

    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    private Long id;

    @Column(nullable = false)
    private String name;

    @Column(name = "thumbs_up", nullable = false)
    private int thumbsUp;

    @Column(name = "thumbs_down", nullable = false)
    private int thumbsDown;

    @Column(name = "created_at", nullable = false)
    private Instant createdAt;

    protected Seller() {}

    public Seller(String name, Instant now) {
        this.name = name;
        this.createdAt = now;
    }

    /** Share of positive ratings, or null with no ratings yet. */
    public Double rating() {
        int total = thumbsUp + thumbsDown;
        return total == 0 ? null : (double) thumbsUp / total;
    }

    public Long getId() { return id; }
    public String getName() { return name; }
    public int getThumbsUp() { return thumbsUp; }
    public int getThumbsDown() { return thumbsDown; }
}
