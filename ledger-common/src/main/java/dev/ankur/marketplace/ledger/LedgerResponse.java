package dev.ankur.marketplace.ledger;

import java.nio.charset.StandardCharsets;

/**
 * Result of a ledger command. Encoded as a pipe-separated line, like the commands.
 *
 * <ul>
 *   <li>{@code OK|<available>}</li>
 *   <li>{@code ERR|<code>}</li>
 *   <li>{@code STATS|sku|total|available|reserved|committed}</li>
 *   <li>{@code RES|sku|qty|status}</li>
 * </ul>
 */
public record LedgerResponse(Code code, long available, InventoryState.SkuStats stats,
                             InventoryState.Reservation reservation) {

    public enum Code {
        OK, INSUFFICIENT_STOCK, UNKNOWN_SKU, UNKNOWN_RESERVATION,
        ALREADY_RELEASED, ALREADY_COMMITTED, INVALID
    }

    public static LedgerResponse ok(long available) { return new LedgerResponse(Code.OK, available, null, null); }
    public static LedgerResponse error(Code code) { return new LedgerResponse(code, -1, null, null); }
    public static LedgerResponse stats(InventoryState.SkuStats s) { return new LedgerResponse(Code.OK, s.available(), s, null); }
    public static LedgerResponse reservation(InventoryState.Reservation r) { return new LedgerResponse(Code.OK, -1, null, r); }

    public boolean isOk() { return code == Code.OK; }

    public String encode() {
        if (stats != null) {
            return "STATS|" + stats.sku() + "|" + stats.total() + "|" + stats.available() + "|"
                    + stats.reserved() + "|" + stats.committed();
        }
        if (reservation != null) {
            return "RES|" + reservation.sku() + "|" + reservation.qty() + "|" + reservation.status();
        }
        return code == Code.OK ? "OK|" + available : "ERR|" + code;
    }

    public byte[] toBytes() { return encode().getBytes(StandardCharsets.UTF_8); }

    public static LedgerResponse decode(String line) {
        String[] p = line.split("\\|", -1);
        return switch (p[0]) {
            case "OK" -> ok(Long.parseLong(p[1]));
            case "ERR" -> error(Code.valueOf(p[1]));
            case "STATS" -> stats(new InventoryState.SkuStats(p[1], Long.parseLong(p[2]),
                    Long.parseLong(p[3]), Long.parseLong(p[4]), Long.parseLong(p[5])));
            case "RES" -> reservation(new InventoryState.Reservation(p[1], Long.parseLong(p[2]),
                    InventoryState.Status.valueOf(p[3])));
            default -> throw new IllegalArgumentException("Bad response: " + line);
        };
    }

    public static LedgerResponse fromBytes(byte[] bytes) {
        return decode(new String(bytes, StandardCharsets.UTF_8));
    }
}
