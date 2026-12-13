package dev.ankur.marketplace.ledger;

/** The ledger did not answer in time, e.g. while a new Raft leader is being elected. */
public class LedgerUnavailableException extends RuntimeException {
    public LedgerUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
