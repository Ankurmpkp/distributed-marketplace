CREATE TABLE orders (
    id               VARCHAR(36)  NOT NULL PRIMARY KEY,
    idempotency_key  VARCHAR(100) NOT NULL,
    sku              VARCHAR(64)  NOT NULL,
    qty              INT          NOT NULL,
    amount_cents     BIGINT       NOT NULL,
    status           VARCHAR(32)  NOT NULL,
    failure_reason   VARCHAR(255),
    created_at       TIMESTAMP(6) NOT NULL,
    updated_at       TIMESTAMP(6) NOT NULL,
    CONSTRAINT uk_orders_idempotency_key UNIQUE (idempotency_key)
);
CREATE INDEX ix_orders_status_updated ON orders (status, updated_at);
CREATE INDEX ix_orders_sku_status ON orders (sku, status);

-- Transactional outbox: written in the same transaction as the order status change,
-- published to Kafka afterwards, so an event is never lost or sent for a rolled-back change.
CREATE TABLE outbox_event (
    id            BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    event_id      VARCHAR(36)  NOT NULL,
    aggregate_id  VARCHAR(36)  NOT NULL,
    type          VARCHAR(40)  NOT NULL,
    payload       TEXT         NOT NULL,
    created_at    TIMESTAMP(6) NOT NULL,
    published_at  TIMESTAMP(6) NULL,
    CONSTRAINT uk_outbox_event_id UNIQUE (event_id)
);
CREATE INDEX ix_outbox_unpublished ON outbox_event (published_at, id);
