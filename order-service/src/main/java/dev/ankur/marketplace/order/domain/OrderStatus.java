package dev.ankur.marketplace.order.domain;

public enum OrderStatus {
    /** Row written, stock not yet confirmed. */
    PENDING,
    /** Stock reserved on the ledger and payment captured, but the ledger commit has not been acknowledged yet. */
    PAID_PENDING_COMMIT,
    CONFIRMED,
    REJECTED_OUT_OF_STOCK,
    PAYMENT_FAILED,
    /** Something we depend on was unavailable; any reservation was released. */
    FAILED;

    public boolean isFinal() {
        return this == CONFIRMED || this == REJECTED_OUT_OF_STOCK || this == PAYMENT_FAILED || this == FAILED;
    }
}
