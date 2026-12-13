package dev.ankur.marketplace.ledger;

import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;

/**
 * Deterministic inventory state that every Raft node applies in log order.
 *
 * <p>Rules that make writes safe to retry and safe across leader changes:
 * <ul>
 *   <li>Every reservation is keyed by an id chosen by the caller (the order id). Applying the
 *       same command twice returns the first result and changes nothing.</li>
 *   <li>Stock is only taken by RESERVE and only returned by RELEASE, so
 *       {@code available + reserved + committed == total} always holds.</li>
 *   <li>A RELEASE for an id the ledger has never seen leaves a tombstone. If a delayed retry of
 *       the original RESERVE arrives later, it is refused instead of leaking stock.</li>
 * </ul>
 *
 * <p>This class is not thread safe by itself. The Raft state machine applies entries one at a
 * time; queries take the same lock.
 */
public final class InventoryState {

    public enum Status { RESERVED, COMMITTED, RELEASED, REJECTED }

    public record Reservation(String sku, long qty, Status status) {}

    public record SkuStats(String sku, long total, long available, long reserved, long committed) {}

    private final Map<String, Long> totals = new TreeMap<>();
    private final Map<String, Long> available = new HashMap<>();
    private final Map<String, Reservation> reservations = new HashMap<>();
    // Running totals so stats are O(1) instead of a scan over every reservation.
    private final Map<String, Long> reservedQty = new HashMap<>();
    private final Map<String, Long> committedQty = new HashMap<>();

    public synchronized LedgerResponse apply(LedgerCommand cmd) {
        return switch (cmd.op()) {
            case CREATE_SKU -> createSku(cmd.sku(), cmd.qty());
            case ADD_STOCK -> addStock(cmd.sku(), cmd.qty());
            case RESERVE -> reserve(cmd.reservationId(), cmd.sku(), cmd.qty());
            case COMMIT -> commit(cmd.reservationId());
            case RELEASE -> release(cmd.reservationId());
            default -> throw new IllegalArgumentException("Not a write command: " + cmd.op());
        };
    }

    public synchronized LedgerResponse query(LedgerCommand cmd) {
        return switch (cmd.op()) {
            case GET_STATS -> {
                SkuStats s = stats(cmd.sku());
                yield s == null ? LedgerResponse.error(LedgerResponse.Code.UNKNOWN_SKU)
                        : LedgerResponse.stats(s);
            }
            case GET_RESERVATION -> {
                Reservation r = reservations.get(cmd.reservationId());
                yield r == null ? LedgerResponse.error(LedgerResponse.Code.UNKNOWN_RESERVATION)
                        : LedgerResponse.reservation(r);
            }
            default -> throw new IllegalArgumentException("Not a query: " + cmd.op());
        };
    }

    private LedgerResponse createSku(String sku, long qty) {
        if (qty < 0) return LedgerResponse.error(LedgerResponse.Code.INVALID);
        if (totals.containsKey(sku)) {
            // Idempotent create: same request replayed returns the existing SKU.
            return LedgerResponse.ok(available.get(sku));
        }
        totals.put(sku, qty);
        available.put(sku, qty);
        return LedgerResponse.ok(qty);
    }

    private LedgerResponse addStock(String sku, long qty) {
        if (qty <= 0) return LedgerResponse.error(LedgerResponse.Code.INVALID);
        if (!totals.containsKey(sku)) return LedgerResponse.error(LedgerResponse.Code.UNKNOWN_SKU);
        totals.merge(sku, qty, Long::sum);
        long now = available.merge(sku, qty, Long::sum);
        return LedgerResponse.ok(now);
    }

    private LedgerResponse reserve(String id, String sku, long qty) {
        Reservation existing = reservations.get(id);
        if (existing != null) {
            return switch (existing.status()) {
                case RESERVED, COMMITTED -> LedgerResponse.ok(available.getOrDefault(existing.sku(), 0L));
                case RELEASED -> LedgerResponse.error(LedgerResponse.Code.ALREADY_RELEASED);
                case REJECTED -> LedgerResponse.error(LedgerResponse.Code.INSUFFICIENT_STOCK);
            };
        }
        if (qty <= 0) return LedgerResponse.error(LedgerResponse.Code.INVALID);
        Long avail = available.get(sku);
        if (avail == null) return LedgerResponse.error(LedgerResponse.Code.UNKNOWN_SKU);
        if (avail < qty) {
            reservations.put(id, new Reservation(sku, qty, Status.REJECTED));
            return LedgerResponse.error(LedgerResponse.Code.INSUFFICIENT_STOCK);
        }
        available.put(sku, avail - qty);
        reservedQty.merge(sku, qty, Long::sum);
        reservations.put(id, new Reservation(sku, qty, Status.RESERVED));
        return LedgerResponse.ok(avail - qty);
    }

    private LedgerResponse commit(String id) {
        Reservation r = reservations.get(id);
        if (r == null) return LedgerResponse.error(LedgerResponse.Code.UNKNOWN_RESERVATION);
        return switch (r.status()) {
            case COMMITTED -> LedgerResponse.ok(available.get(r.sku()));
            case RESERVED -> {
                reservedQty.merge(r.sku(), -r.qty(), Long::sum);
                committedQty.merge(r.sku(), r.qty(), Long::sum);
                reservations.put(id, new Reservation(r.sku(), r.qty(), Status.COMMITTED));
                yield LedgerResponse.ok(available.get(r.sku()));
            }
            case RELEASED -> LedgerResponse.error(LedgerResponse.Code.ALREADY_RELEASED);
            case REJECTED -> LedgerResponse.error(LedgerResponse.Code.INSUFFICIENT_STOCK);
        };
    }

    private LedgerResponse release(String id) {
        Reservation r = reservations.get(id);
        if (r == null) {
            // Tombstone: a late RESERVE with this id must not take stock.
            reservations.put(id, new Reservation("", 0, Status.RELEASED));
            return LedgerResponse.ok(0);
        }
        return switch (r.status()) {
            case RELEASED, REJECTED -> LedgerResponse.ok(available.getOrDefault(r.sku(), 0L));
            case RESERVED -> {
                long now = available.merge(r.sku(), r.qty(), Long::sum);
                reservedQty.merge(r.sku(), -r.qty(), Long::sum);
                reservations.put(id, new Reservation(r.sku(), r.qty(), Status.RELEASED));
                yield LedgerResponse.ok(now);
            }
            case COMMITTED -> LedgerResponse.error(LedgerResponse.Code.ALREADY_COMMITTED);
        };
    }

    public synchronized SkuStats stats(String sku) {
        Long total = totals.get(sku);
        if (total == null) return null;
        return new SkuStats(sku, total, available.get(sku),
                reservedQty.getOrDefault(sku, 0L), committedQty.getOrDefault(sku, 0L));
    }

    // ---- snapshot support (used by the Raft state machine) ----

    public synchronized void writeTo(DataOutputStream out) throws IOException {
        out.writeInt(totals.size());
        for (var e : totals.entrySet()) {
            out.writeUTF(e.getKey());
            out.writeLong(e.getValue());
            out.writeLong(available.get(e.getKey()));
        }
        out.writeInt(reservations.size());
        for (var e : reservations.entrySet()) {
            out.writeUTF(e.getKey());
            out.writeUTF(e.getValue().sku());
            out.writeLong(e.getValue().qty());
            out.writeByte(e.getValue().status().ordinal());
        }
    }

    public synchronized void readFrom(DataInputStream in) throws IOException {
        totals.clear();
        available.clear();
        reservations.clear();
        reservedQty.clear();
        committedQty.clear();
        int skus = in.readInt();
        for (int i = 0; i < skus; i++) {
            String sku = in.readUTF();
            totals.put(sku, in.readLong());
            available.put(sku, in.readLong());
        }
        int res = in.readInt();
        for (int i = 0; i < res; i++) {
            String id = in.readUTF();
            String sku = in.readUTF();
            long qty = in.readLong();
            Status st = Status.values()[in.readByte()];
            reservations.put(id, new Reservation(sku, qty, st));
            if (st == Status.RESERVED) reservedQty.merge(sku, qty, Long::sum);
            if (st == Status.COMMITTED) committedQty.merge(sku, qty, Long::sum);
        }
    }
}
