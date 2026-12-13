package dev.ankur.marketplace.order;

import dev.ankur.marketplace.ledger.LedgerClient;
import dev.ankur.marketplace.ledger.LedgerResponse;
import dev.ankur.marketplace.ledger.LedgerUnavailableException;
import dev.ankur.marketplace.order.client.CatalogClient;
import dev.ankur.marketplace.order.client.PaymentClient;
import dev.ankur.marketplace.order.domain.*;
import dev.ankur.marketplace.order.jobs.Reconciler;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.testcontainers.service.connection.ServiceConnection;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.*;

/**
 * Checkout flow against a real MySQL (Testcontainers). The ledger, payment provider and catalog
 * are mocked so each failure path can be forced.
 */
@SpringBootTest(properties = {"marketplace.scheduling.enabled=false", "marketplace.stuck-order-seconds=0"})
@AutoConfigureMockMvc
@Testcontainers
class OrderServiceTest {

    @Container
    @ServiceConnection
    static MySQLContainer<?> mysql = new MySQLContainer<>("mysql:8.4");

    @MockitoBean LedgerClient ledger;
    @MockitoBean PaymentClient payments;
    @MockitoBean CatalogClient catalog;

    @Autowired OrderService service;
    @Autowired OrderRepository orders;
    @Autowired OutboxRepository outbox;
    @Autowired Reconciler reconciler;
    @Autowired MockMvc mvc;

    private static final LedgerResponse OK = LedgerResponse.ok(10);

    @BeforeEach
    void setUp() {
        when(catalog.find("SKU-1")).thenReturn(Optional.of(new CatalogClient.Product("SKU-1", "Ticket", 2500)));
        when(catalog.find("NOPE")).thenReturn(Optional.empty());
    }

    private static String key() {
        return UUID.randomUUID().toString();
    }

    @Test
    void confirmsOrderAndWritesOutboxEvent() {
        when(ledger.reserve(anyString(), eq("SKU-1"), eq(2L))).thenReturn(OK);
        when(payments.charge(anyString(), eq(5000L))).thenReturn(PaymentClient.Outcome.CAPTURED);
        when(ledger.commit(anyString())).thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 2).order();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(o.getAmountCents()).isEqualTo(5000);
        assertThat(outbox.findByAggregateIdOrderById(o.getId()))
                .singleElement()
                .satisfies(e -> {
                    assertThat(e.getType()).isEqualTo("ORDER_CONFIRMED");
                    assertThat(e.getPayload()).contains("\"sku\":\"SKU-1\"").contains("\"qty\":2");
                });
    }

    @Test
    void retryWithSameKeyReturnsOriginalOrderAndReservesOnce() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.CAPTURED);
        when(ledger.commit(anyString())).thenReturn(OK);
        String key = key();

        var first = service.place(key, "SKU-1", 1);
        var second = service.place(key, "SKU-1", 1);

        assertThat(second.replayed()).isTrue();
        assertThat(second.order().getId()).isEqualTo(first.order().getId());
        verify(ledger, times(1)).reserve(anyString(), any(), anyLong());
        verify(payments, times(1)).charge(anyString(), anyLong());
    }

    @Test
    void outOfStockIsRejectedWithoutCharging() {
        when(ledger.reserve(anyString(), any(), anyLong()))
                .thenReturn(LedgerResponse.error(LedgerResponse.Code.INSUFFICIENT_STOCK));

        Order o = service.place(key(), "SKU-1", 1).order();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.REJECTED_OUT_OF_STOCK);
        verifyNoInteractions(payments);
    }

    @Test
    void declinedPaymentReleasesStock() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.DECLINED);
        when(ledger.release(anyString())).thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 1).order();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
        verify(ledger).release(o.getId());
        verify(ledger, never()).commit(anyString());
    }

    @Test
    void openCircuitFailsFastAndReleasesStock() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.CIRCUIT_OPEN);
        when(ledger.release(anyString())).thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 1).order();

        assertThat(o.getStatus()).isEqualTo(OrderStatus.PAYMENT_FAILED);
        assertThat(o.getFailureReason()).isEqualTo("payment provider unavailable");
        verify(ledger).release(o.getId());
    }

    @Test
    void providerErrorVoidsChargeAndReleasesStock() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.PROVIDER_ERROR);
        when(ledger.release(anyString())).thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 1).order();

        verify(payments).voidCharge(o.getId());
        verify(ledger).release(o.getId());
    }

    @Test
    void unansweredCommitIsRetriedByReconciler() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.CAPTURED);
        when(ledger.commit(anyString()))
                .thenThrow(new LedgerUnavailableException("leader election", null))
                .thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 1).order();
        assertThat(o.getStatus()).isEqualTo(OrderStatus.PAID_PENDING_COMMIT);

        reconciler.retryPendingCommits();
        assertThat(orders.findById(o.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void stuckOrderIsReleasedByReconcilerWhenLedgerComesBack() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.DECLINED);
        when(ledger.release(anyString()))
                .thenThrow(new LedgerUnavailableException("down", null))
                .thenReturn(OK);

        Order o = service.place(key(), "SKU-1", 1).order();
        assertThat(o.getStatus()).isEqualTo(OrderStatus.PENDING);

        reconciler.reconcileStuckPending();
        assertThat(orders.findById(o.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.FAILED);
        verify(ledger, times(2)).release(o.getId());
    }

    @Test
    void reconcilerConfirmsOrderWhoseCommitAlreadyLanded() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.DECLINED);
        when(ledger.release(anyString()))
                .thenThrow(new LedgerUnavailableException("down", null))
                .thenReturn(LedgerResponse.error(LedgerResponse.Code.ALREADY_COMMITTED));

        Order o = service.place(key(), "SKU-1", 1).order();
        reconciler.reconcileStuckPending();
        assertThat(orders.findById(o.getId()).orElseThrow().getStatus()).isEqualTo(OrderStatus.CONFIRMED);
    }

    @Test
    void finalStatusIsNeverOverwritten() {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.CAPTURED);
        when(ledger.commit(anyString())).thenReturn(OK);
        Order o = service.place(key(), "SKU-1", 1).order();

        Order after = service.finish(o.getId(), OrderStatus.FAILED, "late reconciler");
        assertThat(after.getStatus()).isEqualTo(OrderStatus.CONFIRMED);
        assertThat(outbox.findByAggregateIdOrderById(o.getId())).hasSize(1);
    }

    @Test
    void unknownProductIsRejected() {
        assertThatThrownBy(() -> service.place(key(), "NOPE", 1))
                .isInstanceOf(OrderService.UnknownProductException.class);
    }

    @Test
    void httpStatusCodes() throws Exception {
        when(ledger.reserve(anyString(), any(), anyLong())).thenReturn(OK);
        when(payments.charge(anyString(), anyLong())).thenReturn(PaymentClient.Outcome.CAPTURED);
        when(ledger.commit(anyString())).thenReturn(OK);
        String key = key();
        String body = "{\"sku\":\"SKU-1\",\"qty\":1}";

        mvc.perform(post("/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "false"))
                .andExpect(jsonPath("$.status").value("CONFIRMED"));
        mvc.perform(post("/orders").header("Idempotency-Key", key).contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isCreated())
                .andExpect(header().string("Idempotent-Replayed", "true"));
        mvc.perform(post("/orders").contentType(MediaType.APPLICATION_JSON).content(body))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/orders").header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sku\":\"SKU-1\",\"qty\":0}"))
                .andExpect(status().isBadRequest());
        mvc.perform(post("/orders").header("Idempotency-Key", key()).contentType(MediaType.APPLICATION_JSON)
                        .content("{\"sku\":\"NOPE\",\"qty\":1}"))
                .andExpect(status().isUnprocessableEntity());
    }
}
