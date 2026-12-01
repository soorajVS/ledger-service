package io.github.soorajvs.ledger.api;

public class IdempotencyConflictException extends RuntimeException {
    public IdempotencyConflictException(String idempotencyKey) {
        super("Transaction with idempotency key " + idempotencyKey + " was already used with different entries");
    }
}
