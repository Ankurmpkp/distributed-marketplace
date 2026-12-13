package dev.ankur.marketplace.catalog.api;

import dev.ankur.marketplace.catalog.ItemService;
import dev.ankur.marketplace.catalog.ItemView;
import dev.ankur.marketplace.catalog.SellerService;
import dev.ankur.marketplace.catalog.domain.Condition;
import dev.ankur.marketplace.catalog.domain.Seller;
import dev.ankur.marketplace.ledger.InventoryState;
import jakarta.validation.Valid;
import jakarta.validation.constraints.*;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Sort;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.Set;

@RestController
public class CatalogController {

    public record CreateSellerRequest(@NotBlank @Size(max = 100) String name) {}

    public record SellerView(Long id, String name, int thumbsUp, int thumbsDown, Double rating) {
        static SellerView of(Seller s) {
            return new SellerView(s.getId(), s.getName(), s.getThumbsUp(), s.getThumbsDown(), s.rating());
        }
    }

    public record FeedbackRequest(@NotBlank @Size(max = 36) String orderId, boolean positive) {}

    public record CreateItemRequest(@NotNull Long sellerId,
                                    @NotBlank @Size(max = 200) String name,
                                    @NotBlank @Size(max = 40) String category,
                                    @NotNull Condition condition,
                                    @Min(1) long priceCents,
                                    @Size(max = 5) Set<@Size(max = 40) String> keywords,
                                    @Min(0) long quantity) {}

    public record PriceRequest(@Min(1) long priceCents) {}

    public record StockRequest(@Min(1) long quantity) {}

    private final ItemService items;
    private final SellerService sellers;

    public CatalogController(ItemService items, SellerService sellers) {
        this.items = items;
        this.sellers = sellers;
    }

    @PostMapping("/sellers")
    @ResponseStatus(HttpStatus.CREATED)
    public SellerView createSeller(@Valid @RequestBody CreateSellerRequest req) {
        return SellerView.of(sellers.create(req.name()));
    }

    @GetMapping("/sellers/{id}")
    public SellerView seller(@PathVariable long id) {
        return SellerView.of(sellers.get(id));
    }

    @PostMapping("/sellers/{id}/feedback")
    public Map<String, Object> feedback(@PathVariable long id, @Valid @RequestBody FeedbackRequest req) {
        boolean counted = sellers.rate(id, req.orderId(), req.positive());
        return Map.of("counted", counted, "seller", SellerView.of(sellers.get(id)));
    }

    @GetMapping("/sellers/{id}/items")
    public Page<ItemView> sellerItems(@PathVariable long id, @RequestParam(defaultValue = "0") int page) {
        return items.bySeller(id, PageRequest.of(page, 20, Sort.by("createdAt").descending()));
    }

    @PostMapping("/items")
    @ResponseStatus(HttpStatus.CREATED)
    public ItemView createItem(@Valid @RequestBody CreateItemRequest req) {
        return items.create(new ItemService.NewItem(req.sellerId(), req.name(), req.category(), req.condition(),
                req.priceCents(), req.keywords(), req.quantity()));
    }

    @GetMapping("/items/{sku}")
    public ItemView item(@PathVariable String sku) {
        return items.get(sku);
    }

    @GetMapping("/items")
    public Page<ItemView> search(@RequestParam(required = false) String keyword,
                                 @RequestParam(required = false) String category,
                                 @RequestParam(defaultValue = "0") @Min(0) int page,
                                 @RequestParam(defaultValue = "20") @Min(1) @Max(100) int size) {
        return items.search(keyword, category, PageRequest.of(page, size, Sort.by("priceCents")));
    }

    @PutMapping("/items/{sku}/price")
    public ItemView changePrice(@PathVariable String sku, @Valid @RequestBody PriceRequest req) {
        return items.changePrice(sku, req.priceCents());
    }

    @GetMapping("/items/{sku}/availability")
    public InventoryState.SkuStats availability(@PathVariable String sku) {
        return items.availability(sku);
    }

    @PostMapping("/items/{sku}/stock")
    public InventoryState.SkuStats addStock(@PathVariable String sku, @Valid @RequestBody StockRequest req) {
        return items.addStock(sku, req.quantity());
    }

    @ExceptionHandler(ItemService.NotFoundException.class)
    ProblemDetail notFound(ItemService.NotFoundException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.NOT_FOUND, e.getMessage());
    }
}
