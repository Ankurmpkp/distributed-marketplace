package dev.ankur.marketplace.catalog.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface SellerRepository extends JpaRepository<Seller, Long> {

    /** Atomic increment in SQL, so concurrent ratings are never lost to a read-modify-write race. */
    @Modifying
    @Query(value = "UPDATE seller SET thumbs_up = thumbs_up + :up, thumbs_down = thumbs_down + :down WHERE id = :id",
            nativeQuery = true)
    int addRating(long id, int up, int down);

    @Modifying
    @Query(value = "INSERT IGNORE INTO seller_feedback (order_id, seller_id, positive, created_at) VALUES (:orderId, :sellerId, :positive, NOW(6))",
            nativeQuery = true)
    int insertFeedback(String orderId, long sellerId, boolean positive);
}
