package dev.ankur.marketplace.ledger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;

import static dev.ankur.marketplace.ledger.LedgerResponse.Code.*;
import static org.assertj.core.api.Assertions.assertThat;

class InventoryStateTest {

    private InventoryState state;

    @BeforeEach
    void setUp() {
        state = new InventoryState();
        state.apply(LedgerCommand.createSku("SKU-1", 3));
    }

    @Test
    void reserveTakesStockUntilEmpty() {
        assertThat(state.apply(LedgerCommand.reserve("a", "SKU-1", 2)).available()).isEqualTo(1);
        assertThat(state.apply(LedgerCommand.reserve("b", "SKU-1", 2)).code()).isEqualTo(INSUFFICIENT_STOCK);
        assertThat(state.apply(LedgerCommand.reserve("c", "SKU-1", 1)).available()).isZero();
        assertInvariant();
    }

    @Test
    void replayedReserveIsAppliedOnce() {
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        assertThat(state.stats("SKU-1").available()).isEqualTo(2);
        assertThat(state.stats("SKU-1").reserved()).isEqualTo(1);
    }

    @Test
    void rejectedReserveStaysRejectedOnReplay() {
        assertThat(state.apply(LedgerCommand.reserve("big", "SKU-1", 5)).code()).isEqualTo(INSUFFICIENT_STOCK);
        state.apply(LedgerCommand.addStock("SKU-1", 10));
        // A retry of the same request must give the same answer, even though stock is now there.
        assertThat(state.apply(LedgerCommand.reserve("big", "SKU-1", 5)).code()).isEqualTo(INSUFFICIENT_STOCK);
    }

    @Test
    void releaseReturnsStockAndIsIdempotent() {
        state.apply(LedgerCommand.reserve("a", "SKU-1", 2));
        state.apply(LedgerCommand.release("a"));
        state.apply(LedgerCommand.release("a"));
        assertThat(state.stats("SKU-1").available()).isEqualTo(3);
        assertInvariant();
    }

    @Test
    void releaseBeforeReserveLeavesTombstone() {
        // The order service timed out, released, and then the original reserve arrived late.
        state.apply(LedgerCommand.release("late"));
        assertThat(state.apply(LedgerCommand.reserve("late", "SKU-1", 1)).code()).isEqualTo(ALREADY_RELEASED);
        assertThat(state.stats("SKU-1").available()).isEqualTo(3);
    }

    @Test
    void committedReservationCannotBeReleased() {
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        assertThat(state.apply(LedgerCommand.commit("a")).isOk()).isTrue();
        assertThat(state.apply(LedgerCommand.release("a")).code()).isEqualTo(ALREADY_COMMITTED);
        assertThat(state.stats("SKU-1").committed()).isEqualTo(1);
        assertInvariant();
    }

    @Test
    void releasedReservationCannotBeCommitted() {
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        state.apply(LedgerCommand.release("a"));
        assertThat(state.apply(LedgerCommand.commit("a")).code()).isEqualTo(ALREADY_RELEASED);
    }

    @Test
    void unknownSkuAndInvalidQuantity() {
        assertThat(state.apply(LedgerCommand.reserve("x", "NOPE", 1)).code()).isEqualTo(UNKNOWN_SKU);
        assertThat(state.apply(LedgerCommand.reserve("y", "SKU-1", 0)).code()).isEqualTo(INVALID);
    }

    @Test
    void snapshotRoundTrip() throws Exception {
        state.apply(LedgerCommand.reserve("a", "SKU-1", 1));
        state.apply(LedgerCommand.reserve("b", "SKU-1", 1));
        state.apply(LedgerCommand.commit("b"));
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        state.writeTo(new DataOutputStream(bytes));

        InventoryState restored = new InventoryState();
        restored.readFrom(new DataInputStream(new ByteArrayInputStream(bytes.toByteArray())));
        assertThat(restored.stats("SKU-1")).isEqualTo(state.stats("SKU-1"));
        assertThat(restored.apply(LedgerCommand.reserve("a", "SKU-1", 1)).isOk()).isTrue();
        assertThat(restored.stats("SKU-1").available()).isEqualTo(1);
    }

    @Test
    void wireFormatRoundTrip() {
        LedgerCommand cmd = LedgerCommand.reserve("ord-1", "SKU-1", 4);
        assertThat(LedgerCommand.decode(cmd.encode())).isEqualTo(cmd);
        LedgerResponse stats = LedgerResponse.stats(new InventoryState.SkuStats("S", 10, 5, 3, 2));
        assertThat(LedgerResponse.decode(stats.encode())).isEqualTo(stats);
        assertThat(LedgerResponse.decode("ERR|INSUFFICIENT_STOCK").code()).isEqualTo(INSUFFICIENT_STOCK);
    }

    private void assertInvariant() {
        InventoryState.SkuStats s = state.stats("SKU-1");
        assertThat(s.available()).isNotNegative();
        assertThat(s.available() + s.reserved() + s.committed()).isEqualTo(s.total());
    }
}
