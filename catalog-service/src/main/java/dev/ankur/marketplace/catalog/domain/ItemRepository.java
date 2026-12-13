package dev.ankur.marketplace.catalog.domain;

import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;

public interface ItemRepository extends JpaRepository<Item, String> {

    /**
     * Keyword and category search. All values are bound parameters; the seed project built this
     * SQL by string concatenation, which allowed SQL injection.
     */
    @Query(value = """
            select distinct i from Item i left join i.keywords k
            where (:keyword is null or k = :keyword or lower(i.name) like lower(concat('%', :keyword, '%')))
              and (:category is null or i.category = :category)
            """,
            countQuery = """
            select count(distinct i) from Item i left join i.keywords k
            where (:keyword is null or k = :keyword or lower(i.name) like lower(concat('%', :keyword, '%')))
              and (:category is null or i.category = :category)
            """)
    Page<Item> search(String keyword, String category, Pageable pageable);

    Page<Item> findBySellerId(Long sellerId, Pageable pageable);

    @Modifying
    @Query(value = "UPDATE item SET sold_count = sold_count + :qty WHERE sku = :sku", nativeQuery = true)
    int addSold(String sku, long qty);

    @Modifying
    @Query(value = "INSERT IGNORE INTO processed_event (event_id, processed_at) VALUES (:eventId, NOW(6))", nativeQuery = true)
    int markProcessed(String eventId);
}
