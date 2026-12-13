package dev.ankur.marketplace.catalog;

import dev.ankur.marketplace.ledger.InventoryState;
import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.cache.CacheManager;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.*;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

@SpringBootTest(properties = "spring.kafka.listener.auto-startup=false")
@AutoConfigureMockMvc
@Testcontainers
class CatalogServiceTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @Container
    @ServiceConnection(name = "redis")
    static GenericContainer<?> redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @MockitoBean LedgerClient ledger;

    @Autowired MockMvc mvc;
    @Autowired ItemService items;
    @Autowired SellerService sellers;
    @Autowired OrderEventListener listener;
    @Autowired CacheManager caches;

    long sellerId;

    @BeforeEach
    void setUp() {
        when(ledger.createSku(anyString(), anyLong())).thenReturn(LedgerResponse.ok(0));
        sellerId = sellers.create("Acme").getId();
    }

    private ItemView newItem(String name, String category, Set<String> keywords) {
        return items.create(new ItemService.NewItem(sellerId, name, category,
                dev.ankur.marketplace.catalog.domain.Condition.NEW, 1999, keywords, 50));
    }

    @Test
    void createRegistersStockOnTheLedger() {
        ItemView v = newItem("Concert ticket", "tickets", Set.of("Music", " live "));
        verify(ledger).createSku(v.sku(), 50);
        assertThat(v.keywords()).containsExactly("live", "music");
    }

    @Test
    void itemReadsAreCachedAndPriceChangesEvict() {
        ItemView v = newItem("Lamp", "home", Set.of());
        items.get(v.sku());
        assertThat(caches.getCache(ItemService.ITEM_CACHE).get(v.sku())).isNotNull();

        items.changePrice(v.sku(), 2500);
        assertThat(caches.getCache(ItemService.ITEM_CACHE).get(v.sku())).isNull();
        assertThat(items.get(v.sku()).priceCents()).isEqualTo(2500);
    }

    @Test
    void searchByKeywordAndCategory() throws Exception {
        String tag = "kw" + UUID.randomUUID().toString().substring(0, 6);
        newItem("Red bike", "sports", Set.of(tag));
        newItem("Blue bike", "sports", Set.of(tag));
        newItem("Bike poster", "art", Set.of(tag));

        mvc.perform(get("/items").param("keyword", tag).param("category", "sports"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(2));
        mvc.perform(get("/items").param("keyword", tag))
                .andExpect(jsonPath("$.totalElements").value(3));
    }

    @Test
    void searchTreatsInputAsDataNotSql() throws Exception {
        newItem("Safe item", "misc", Set.of());
        mvc.perform(get("/items").param("keyword", "\" OR 1=1 --"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.totalElements").value(0));
    }

    @Test
    void orderEventsAreAppliedOnce() throws Exception {
        ItemView v = newItem("Mug", "home", Set.of());
        String event = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"type\":\"ORDER_CONFIRMED\",\"sku\":\""
                + v.sku() + "\",\"qty\":3}";
        listener.onEvent(event);
        listener.onEvent(event); // redelivered
        listener.onEvent(event.replace("ORDER_CONFIRMED", "ORDER_PAYMENT_FAILED"));
        assertThat(items.get(v.sku()).soldCount()).isEqualTo(3);
    }

    @Test
    void feedbackCountsOncePerOrder() {
        assertThat(sellers.rate(sellerId, "order-1", true)).isTrue();
        assertThat(sellers.rate(sellerId, "order-1", true)).isFalse();
        assertThat(sellers.rate(sellerId, "order-2", false)).isTrue();
        var s = sellers.get(sellerId);
        assertThat(s.getThumbsUp()).isEqualTo(1);
        assertThat(s.getThumbsDown()).isEqualTo(1);
        assertThat(s.rating()).isEqualTo(0.5);
    }

    @Test
    void httpApi() throws Exception {
        when(ledger.stats(anyString())).thenAnswer(inv ->
                LedgerResponse.stats(new InventoryState.SkuStats(inv.getArgument(0), 50, 48, 1, 1)));
        String body = "{\"sellerId\":" + sellerId + ",\"name\":\"Ticket\",\"category\":\"tickets\","
                + "\"condition\":\"NEW\",\"priceCents\":2500,\"keywords\":[\"music\"],\"quantity\":50}";
        String sku = com.jayway.jsonpath.JsonPath.read(
                mvc.perform(post("/items").contentType(MediaType.APPLICATION_JSON).content(body))
                        .andExpect(status().isCreated())
                        .andReturn().getResponse().getContentAsString(), "$.sku");

        mvc.perform(get("/items/" + sku)).andExpect(jsonPath("$.priceCents").value(2500));
        mvc.perform(get("/items/" + sku + "/availability")).andExpect(jsonPath("$.available").value(48));
        mvc.perform(get("/items/nope")).andExpect(status().isNotFound());
        mvc.perform(post("/items").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("2500", "0")))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/items").contentType(MediaType.APPLICATION_JSON)
                        .content(body.replace("\"sellerId\":" + sellerId, "\"sellerId\":999999")))
                .andExpect(status().isNotFound());
    }
}
