package io.github.soorajvs.ledger.api;

import io.github.soorajvs.ledger.core.Transaction;

public sealed interface RecordResult permits RecordResult.Created, RecordResult.Duplicate {
    Transaction transaction();
    record Created(Transaction transaction)   implements RecordResult { }
    record Duplicate(Transaction transaction) implements RecordResult { }   // holds the EXISTING one
}
