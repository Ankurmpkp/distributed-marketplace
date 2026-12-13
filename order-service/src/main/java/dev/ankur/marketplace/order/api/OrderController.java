package dev.ankur.marketplace.order.api;

import dev.ankur.marketplace.order.OrderService;
import dev.ankur.marketplace.order.domain.Order;
import dev.ankur.marketplace.order.domain.OrderRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;

@RestController
@RequestMapping("/orders")
public class OrderController {

    public record PlaceOrderRequest(@NotBlank @Size(max = 64) String sku, @Min(1) @Max(10) int qty) {}

    public record OrderView(String id, String sku, int qty, long amountCents, String status,
                            String failureReason, Instant createdAt) {
        static OrderView of(Order o) {
            return new OrderView(o.getId(), o.getSku(), o.getQty(), o.getAmountCents(),
                    o.getStatus().name(), o.getFailureReason(), o.getCreatedAt());
        }
    }

    private final OrderService service;
    private final OrderRepository orders;

    public OrderController(OrderService service, OrderRepository orders) {
        this.service = service;
        this.orders = orders;
    }

    /**
     * Places an order. Clients must send an {@code Idempotency-Key}; retrying with the same key
     * returns the original order instead of buying twice.
     */
    @PostMapping
    public ResponseEntity<OrderView> place(@RequestHeader("Idempotency-Key") @NotBlank @Size(max = 100) String key,
                                           @Valid @RequestBody PlaceOrderRequest req) {
        OrderService.PlaceResult result = service.place(key, req.sku(), req.qty());
        Order o = result.order();
        return ResponseEntity.status(httpStatus(o))
                .header("Idempotent-Replayed", String.valueOf(result.replayed()))
                .body(OrderView.of(o));
    }

    @GetMapping("/{id}")
    public ResponseEntity<OrderView> get(@PathVariable String id) {
        return orders.findById(id).map(o -> ResponseEntity.ok(OrderView.of(o)))
                .orElse(ResponseEntity.notFound().build());
    }

    static HttpStatus httpStatus(Order o) {
        return switch (o.getStatus()) {
            case CONFIRMED -> HttpStatus.CREATED;
            case REJECTED_OUT_OF_STOCK -> HttpStatus.CONFLICT;
            case PAYMENT_FAILED -> HttpStatus.PAYMENT_REQUIRED;
            case FAILED -> HttpStatus.SERVICE_UNAVAILABLE;
            case PENDING, PAID_PENDING_COMMIT -> HttpStatus.ACCEPTED;
        };
    }

    @ExceptionHandler(OrderService.UnknownProductException.class)
    ProblemDetail unknownProduct(OrderService.UnknownProductException e) {
        return ProblemDetail.forStatusAndDetail(HttpStatus.UNPROCESSABLE_ENTITY, e.getMessage());
    }
}
