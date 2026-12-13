package dev.ankur.marketplace.catalog;

import dev.ankur.marketplace.ledger.LedgerClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.cache.RedisCacheManagerBuilderCustomizer;
import org.springframework.cache.annotation.EnableCaching;
import org.springframework.context.annotation.Bean;
import org.springframework.data.redis.cache.RedisCacheConfiguration;
import org.springframework.data.redis.serializer.Jackson2JsonRedisSerializer;
import org.springframework.data.redis.serializer.RedisSerializationContext;

import java.time.Duration;

@SpringBootApplication
@EnableCaching
public class CatalogApplication {

    public static void main(String[] args) {
        SpringApplication.run(CatalogApplication.class, args);
    }

    @Bean(destroyMethod = "close")
    LedgerClient ledgerClient(@Value("${marketplace.ledger-peers}") String peers) {
        return new LedgerClient(peers);
    }

    /** Item details are read on every checkout; cache them in Redis as JSON for 10 minutes. */
    @Bean
    RedisCacheManagerBuilderCustomizer itemCache() {
        return builder -> builder.withCacheConfiguration(ItemService.ITEM_CACHE,
                RedisCacheConfiguration.defaultCacheConfig()
                        .entryTtl(Duration.ofMinutes(10))
                        .disableCachingNullValues()
                        .serializeValuesWith(RedisSerializationContext.SerializationPair.fromSerializer(
                                new Jackson2JsonRedisSerializer<>(ItemView.class))));
    }
}
