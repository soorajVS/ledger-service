package io.github.soorajvs.ledger.api;

import io.github.soorajvs.ledger.core.Entry;
import io.github.soorajvs.ledger.core.Transaction;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

@Repository
public class TransactionRepository {

    private final JdbcClient jdbcClient;
    private record TransactionRow(UUID id, String idempotencyKey, Instant createdAt) { }
    private static final RowMapper<TransactionRow> TRANSACTION_ROW = (rs, rowNum) -> new TransactionRow(
            rs.getObject("id", UUID.class),
            rs.getString("idempotency_key"),
            rs.getObject("created_at", OffsetDateTime.class).toInstant());

    public TransactionRepository(JdbcClient jdbcClient) {
        this.jdbcClient = jdbcClient;
    }

    @Transactional
    public void save(Transaction transaction) {
        String txSQL = "INSERT INTO transactions (id, idempotency_key, created_at) VALUES (:id, :idempotencyKey, :createdAt)";
        String entrySQL =
                "INSERT INTO entries (transaction_id, line_no, account_id, amount, currency) " +
                        "VALUES (:transactionId, :lineNo, :accountId, :amount, :currency)";
        jdbcClient.sql(txSQL)
                .param("id", transaction.id())
                .param("idempotencyKey", transaction.idempotencyKey())
                .param("createdAt", transaction.createdAt().atOffset(ZoneOffset.UTC))
                .update();
        int rowCount = 0;
        for(Entry entry : transaction.entries()){
            jdbcClient.sql(entrySQL)
                    .param("transactionId", transaction.id())
                    .param("lineNo", rowCount++)
                    .param("accountId", entry.accountId())
                    .param("amount", entry.amount())
                    .param("currency", entry.currency().getCurrencyCode())
                    .update();
        }
    }

    @Transactional(readOnly = true)
    public Optional<Transaction> findById(UUID id) {
        return jdbcClient.sql("SELECT id, idempotency_key, created_at FROM transactions WHERE id = :id")
                .param("id", id)
                .query(TRANSACTION_ROW)
                .optional()                    // 1. transaction row first; empty → stop, no entries query
                .map(this::withEntries);
    }

    private Transaction withEntries(TransactionRow row) {
        List<Entry> entries = jdbcClient.sql("""
                SELECT account_id, amount, currency
                FROM entries
                WHERE transaction_id = :id
                ORDER BY line_no""")
                .param("id", row.id())
                .query(Entry.class)
                .list();
        return new Transaction(row.id(), row.idempotencyKey(), entries, row.createdAt());   // validated here
    }



}
