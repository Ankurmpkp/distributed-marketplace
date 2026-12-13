package dev.ankur.marketplace.catalog;

import dev.ankur.marketplace.catalog.domain.Seller;
import dev.ankur.marketplace.catalog.domain.SellerRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

@Service
public class SellerService {

    private final SellerRepository sellers;

    public SellerService(SellerRepository sellers) {
        this.sellers = sellers;
    }

    @Transactional
    public Seller create(String name) {
        return sellers.save(new Seller(name, Instant.now()));
    }

    @Transactional(readOnly = true)
    public Seller get(long id) {
        return sellers.findById(id).orElseThrow(() -> new ItemService.NotFoundException("Seller " + id));
    }

    /**
     * Records a buyer's thumbs up or down. At most one rating per order: a repeat for the same
     * order is ignored. Returns true if the rating was counted.
     */
    @Transactional
    public boolean rate(long sellerId, String orderId, boolean positive) {
        if (!sellers.existsById(sellerId)) throw new ItemService.NotFoundException("Seller " + sellerId);
        if (sellers.insertFeedback(orderId, sellerId, positive) == 0) return false;
        sellers.addRating(sellerId, positive ? 1 : 0, positive ? 0 : 1);
        return true;
    }
}
