package dev.ankur.marketplace.order.domain;

import jakarta.persistence.LockModeType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Lock;
import org.springframework.data.jpa.repository.Query;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

public interface OrderRepository extends JpaRepository<Order, String> {

    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select o from Order o where o.id = :id")
    Optional<Order> findLockedById(String id);

    Optional<Order> findByIdempotencyKey(String idempotencyKey);

    List<Order> findTop100ByStatusAndUpdatedAtBefore(OrderStatus status, Instant before);

    List<Order> findTop100ByStatus(OrderStatus status);

    @Query("select o.id from Order o where o.sku = :sku and o.status = :status")
    List<String> findIdsBySkuAndStatus(String sku, OrderStatus status);

    @Query("select coalesce(sum(o.qty), 0) from Order o where o.sku = :sku and o.status = :status")
    long sumQtyBySkuAndStatus(String sku, OrderStatus status);
}
