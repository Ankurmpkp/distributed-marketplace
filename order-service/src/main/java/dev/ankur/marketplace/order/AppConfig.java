package dev.ankur.marketplace.order;

import dev.ankur.marketplace.ledger.LedgerClient;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.time.Clock;

@Configuration
public class AppConfig {

    @Bean(destroyMethod = "close")
    LedgerClient ledgerClient(MarketplaceProperties props) {
        return new LedgerClient(props.ledgerPeers());
    }

    @Bean
    Clock clock() {
        return Clock.systemUTC();
    }

    /** Background jobs (outbox publisher, reconciler). Turned off in most tests. */
    @Configuration
    @EnableScheduling
    @ConditionalOnProperty(name = "marketplace.scheduling.enabled", havingValue = "true", matchIfMissing = true)
    static class SchedulingConfig {}
}
