package dev.ankur.marketplace.ledger;

import java.nio.charset.StandardCharsets;

/**
 * A command sent to the ledger. Writes go through the Raft log; queries are answered by the
 * leader after it confirms it is still the leader (linearizable read).
 *
 * <p>Wire format is a single line of pipe-separated fields, e.g. {@code RESERVE|ord-1|SKU-1|2}.
 * It is deliberately human readable so the Raft log can be inspected while debugging.
 */
public record LedgerCommand(Op op, String reservationId, String sku, long qty) {

    public enum Op {
        CREATE_SKU, ADD_STOCK, RESERVE, COMMIT, RELEASE,
        GET_STATS, GET_RESERVATION;

        public boolean isWrite() {
            return this != GET_STATS && this != GET_RESERVATION;
        }
    }

    public LedgerCommand {
        if (reservationId != null && reservationId.contains("|")) throw new IllegalArgumentException("id contains |");
        if (sku != null && sku.contains("|")) throw new IllegalArgumentException("sku contains |");
    }

    public static LedgerCommand createSku(String sku, long qty) { return new LedgerCommand(Op.CREATE_SKU, "", sku, qty); }
    public static LedgerCommand addStock(String sku, long qty) { return new LedgerCommand(Op.ADD_STOCK, "", sku, qty); }
    public static LedgerCommand reserve(String id, String sku, long qty) { return new LedgerCommand(Op.RESERVE, id, sku, qty); }
    public static LedgerCommand commit(String id) { return new LedgerCommand(Op.COMMIT, id, "", 0); }
    public static LedgerCommand release(String id) { return new LedgerCommand(Op.RELEASE, id, "", 0); }
    public static LedgerCommand stats(String sku) { return new LedgerCommand(Op.GET_STATS, "", sku, 0); }
    public static LedgerCommand reservation(String id) { return new LedgerCommand(Op.GET_RESERVATION, id, "", 0); }

    public String encode() {
        return op + "|" + nz(reservationId) + "|" + nz(sku) + "|" + qty;
    }

    public byte[] toBytes() {
        return encode().getBytes(StandardCharsets.UTF_8);
    }

    public static LedgerCommand decode(String line) {
        String[] p = line.split("\\|", -1);
        if (p.length != 4) throw new IllegalArgumentException("Bad command: " + line);
        return new LedgerCommand(Op.valueOf(p[0]), p[1], p[2], Long.parseLong(p[3]));
    }

    public static LedgerCommand fromBytes(byte[] bytes) {
        return decode(new String(bytes, StandardCharsets.UTF_8));
    }

    private static String nz(String s) { return s == null ? "" : s; }
}
