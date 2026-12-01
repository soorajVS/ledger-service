-- V1: core ledger schema.
--
-- The ledger is append-only: rows are inserted, never updated or deleted.
-- Rules that fit in a single row are repeated here as constraints, so data fixed by hand in psql
-- cannot break them. "Entries sum to zero per currency" spans rows, so it is enforced by
-- ledger-core's Transaction and by writing a transaction and its entries in one database transaction.

CREATE TABLE transactions (
    id               uuid        PRIMARY KEY,
    -- The provider's event id (e.g. evt_abc123). Webhooks and SQS deliver at least once, so this
    -- UNIQUE constraint is what makes recording idempotent; INSERT ... ON CONFLICT relies on it.
    idempotency_key  text        NOT NULL,
    -- timestamptz stores an absolute instant (UTC), matching java.time.Instant.
    -- Plain timestamp would silently depend on the server's time zone.
    created_at       timestamptz NOT NULL,

    CONSTRAINT transactions_idempotency_key_uk        UNIQUE (idempotency_key),
    CONSTRAINT transactions_idempotency_key_not_blank CHECK (idempotency_key ~ '\S'),
    CONSTRAINT transactions_idempotency_key_length    CHECK (length(idempotency_key) <= 255)
);

CREATE TABLE entries (
    transaction_id  uuid    NOT NULL,
    -- Position of the entry in Transaction.entries() (0-based). SQL rows have no inherent order,
    -- so this is what lets a loaded transaction come back exactly as it was written.
    line_no         integer NOT NULL,
    account_id      text    NOT NULL,
    -- Minor units (paise, cents); +debit / -credit. bigint is Java's long; never a float type.
    amount          bigint  NOT NULL,
    -- ISO 4217 alphabetic code, as produced by java.util.Currency.getCurrencyCode().
    currency        text    NOT NULL,

    CONSTRAINT entries_pk                     PRIMARY KEY (transaction_id, line_no),
    -- No ON DELETE CASCADE: transactions are never deleted.
    CONSTRAINT entries_transaction_fk         FOREIGN KEY (transaction_id) REFERENCES transactions (id),
    CONSTRAINT entries_line_no_non_negative   CHECK (line_no >= 0),
    CONSTRAINT entries_account_id_not_blank   CHECK (account_id ~ '\S'),
    CONSTRAINT entries_amount_non_zero        CHECK (amount <> 0),
    CONSTRAINT entries_currency_iso_4217      CHECK (currency ~ '^[A-Z]{3}$')
);

-- Serves GET /accounts/{id}/balances:
--   SELECT currency, SUM(amount) FROM entries WHERE account_id = ? GROUP BY currency
-- INCLUDE (amount) means Postgres can answer it from the index alone (an index-only scan, once
-- autovacuum has marked the pages as all-visible).
-- Loading a transaction's entries uses entries_pk, whose leading column is transaction_id.
CREATE INDEX entries_account_currency_idx ON entries (account_id, currency) INCLUDE (amount);
