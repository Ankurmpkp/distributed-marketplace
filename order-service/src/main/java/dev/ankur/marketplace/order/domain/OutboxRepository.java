package dev.ankur.marketplace.order.domain;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;

import java.util.List;

public interface OutboxRepository extends JpaRepository<OutboxEvent, Long> {

    /**
     * Locks a batch of unpublished events. SKIP LOCKED lets several order-service instances
     * publish in parallel without sending the same event twice.
     */
    @Query(value = "SELECT * FROM outbox_event WHERE published_at IS NULL ORDER BY id LIMIT :limit FOR UPDATE SKIP LOCKED",
            nativeQuery = true)
    List<OutboxEvent> lockUnpublished(int limit);

    List<OutboxEvent> findByAggregateIdOrderById(String aggregateId);

    long countByPublishedAtIsNull();
}
