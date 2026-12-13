package dev.ankur.marketplace.order;

import org.springframework.boot.context.properties.ConfigurationProperties;

@ConfigurationProperties(prefix = "marketplace")
public record MarketplaceProperties(
        String ledgerPeers,
        String catalogUrl,
        String paymentUrl,
        long paymentTimeoutMs,
        String orderEventsTopic,
        long stuckOrderSeconds) {}
