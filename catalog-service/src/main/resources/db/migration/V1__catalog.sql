CREATE TABLE seller (
    id          BIGINT       NOT NULL AUTO_INCREMENT PRIMARY KEY,
    name        VARCHAR(100) NOT NULL,
    thumbs_up   INT          NOT NULL DEFAULT 0,
    thumbs_down INT          NOT NULL DEFAULT 0,
    created_at  TIMESTAMP(6) NOT NULL
);

CREATE TABLE item (
    sku          VARCHAR(64)  NOT NULL PRIMARY KEY,
    seller_id    BIGINT       NOT NULL,
    name         VARCHAR(200) NOT NULL,
    category     VARCHAR(40)  NOT NULL,
    item_condition VARCHAR(10) NOT NULL,
    price_cents  BIGINT       NOT NULL,
    sold_count   BIGINT       NOT NULL DEFAULT 0,
    created_at   TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_item_seller FOREIGN KEY (seller_id) REFERENCES seller (id)
);
CREATE INDEX ix_item_seller ON item (seller_id);
CREATE INDEX ix_item_category_price ON item (category, price_cents);

CREATE TABLE item_keyword (
    sku      VARCHAR(64) NOT NULL,
    keyword  VARCHAR(40) NOT NULL,
    PRIMARY KEY (sku, keyword),
    CONSTRAINT fk_keyword_item FOREIGN KEY (sku) REFERENCES item (sku) ON DELETE CASCADE
);
CREATE INDEX ix_item_keyword_keyword ON item_keyword (keyword);

-- One rating per order, so feedback cannot be double counted.
CREATE TABLE seller_feedback (
    order_id   VARCHAR(36)  NOT NULL PRIMARY KEY,
    seller_id  BIGINT       NOT NULL,
    positive   BOOLEAN      NOT NULL,
    created_at TIMESTAMP(6) NOT NULL,
    CONSTRAINT fk_feedback_seller FOREIGN KEY (seller_id) REFERENCES seller (id)
);

-- Kafka delivers at least once; this table makes event handling idempotent.
CREATE TABLE processed_event (
    event_id     VARCHAR(36)  NOT NULL PRIMARY KEY,
    processed_at TIMESTAMP(6) NOT NULL
);
