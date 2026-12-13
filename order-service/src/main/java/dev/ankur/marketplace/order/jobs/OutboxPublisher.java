package dev.ankur.marketplace.order.jobs;

import dev.ankur.marketplace.order.MarketplaceProperties;
import dev.ankur.marketplace.order.domain.OutboxEvent;
import dev.ankur.marketplace.order.domain.OutboxRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Clock;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Moves outbox rows to Kafka. Delivery is at-least-once: if the process dies after sending but
 * before marking the row, the event is sent again, so consumers dedupe on {@code eventId}.
 */
@Component
public class OutboxPublisher {

    private static final Logger log = LoggerFactory.getLogger(OutboxPublisher.class);

    private final OutboxRepository outbox;
    private final KafkaTemplate<String, String> kafka;
    private final TransactionTemplate tx;
    private final MarketplaceProperties props;
    private final Clock clock;

    public OutboxPublisher(OutboxRepository outbox, KafkaTemplate<String, String> kafka, TransactionTemplate tx,
                           MarketplaceProperties props, Clock clock) {
        this.outbox = outbox;
        this.kafka = kafka;
        this.tx = tx;
        this.props = props;
        this.clock = clock;
    }

    @Scheduled(fixedDelay = 200)
    public void publishBatch() {
        try {
            Integer sent;
            do {
                sent = tx.execute(s -> {
                    List<OutboxEvent> batch = outbox.lockUnpublished(200);
                    if (batch.isEmpty()) return 0;
                    // Keyed by order id so all events for one order land on one partition, in order.
                    List<CompletableFuture<?>> acks = batch.stream()
                            .<CompletableFuture<?>>map(e -> kafka.send(props.orderEventsTopic(), e.getAggregateId(), e.getPayload()))
                            .toList();
                    try {
                        CompletableFuture.allOf(acks.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
                    } catch (Exception e) {
                        // Roll back: rows stay unpublished and are retried on the next run.
                        throw new IllegalStateException("Kafka did not acknowledge batch", e);
                    }
                    batch.forEach(e -> e.markPublished(clock.instant()));
                    return batch.size();
                });
            } while (sent != null && sent == 200);
        } catch (Exception e) {
            log.warn("Outbox publish failed, will retry: {}", e.getMessage());
        }
    }
}
