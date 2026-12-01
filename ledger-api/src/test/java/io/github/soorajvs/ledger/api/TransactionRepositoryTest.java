package io.github.soorajvs.ledger.api;

import io.github.soorajvs.ledger.core.Entry;
import io.github.soorajvs.ledger.core.Transaction;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;

import java.time.Instant;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Runs against a real Postgres (Testcontainers) with the Flyway schema applied.
 *
 * Tests are deliberately NOT @Transactional: save() must really commit, and a failed INSERT
 * aborts the surrounding Postgres transaction, which would break any assertion that shares it.
 * Instead, tables are emptied before each test.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class TransactionRepositoryTest {

    private static final Currency INR = Currency.getInstance("INR");
    private static final Currency USD = Currency.getInstance("USD");
    // Postgres timestamptz has microsecond precision, so use a value that survives the round trip.
    private static final Instant CREATED_AT = Instant.parse("2026-03-10T10:00:00.123456Z");

    @Autowired
    private TransactionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void cleanTables() {
        jdbcClient.sql("TRUNCATE entries, transactions").update();
    }

    @Test
    void savedTransactionCanBeLoadedBack() {
        Transaction transaction = twoEntryTransaction("evt_1");

        repository.save(transaction);
        Optional<Transaction> loaded = repository.findById(transaction.id());

        assertEquals(Optional.of(transaction), loaded);
    }

    @Test
    void saveWritesOneTransactionRowAndOneRowPerEntry() {
        Transaction transaction = twoEntryTransaction("evt_1");

        repository.save(transaction);

        assertEquals(1, countTransactions());
        assertEquals(2, countEntries(transaction.id()));
    }

    @Test
    void saveNumbersEntriesFromZeroInListOrder() {
        Transaction transaction = new Transaction(UUID.randomUUID(), "evt_1", List.of(
                new Entry("provider:razorpay", 50000, INR),
                new Entry("customer:42", -30000, INR),
                new Entry("fees:razorpay", -20000, INR)
        ), CREATED_AT);

        repository.save(transaction);

        List<Map<String, Object>> rows = jdbcClient
                .sql("SELECT line_no, account_id FROM entries WHERE transaction_id = :id ORDER BY line_no")
                .param("id", transaction.id())
                .query().listOfRows();
        assertEquals(3, rows.size());
        assertEquals(0, rows.get(0).get("line_no"));
        assertEquals("provider:razorpay", rows.get(0).get("account_id"));
        assertEquals(1, rows.get(1).get("line_no"));
        assertEquals("customer:42", rows.get(1).get("account_id"));
        assertEquals(2, rows.get(2).get("line_no"));
        assertEquals("fees:razorpay", rows.get(2).get("account_id"));
    }

    @Test
    void findByIdPreservesEntryOrder() {
        // Account ids chosen so that alphabetical / insertion-independent ordering would differ
        // from list order; only ORDER BY line_no gives the original order back reliably.
        List<Entry> entries = List.of(
                new Entry("z-account", 100, INR),
                new Entry("a-account", -40, INR),
                new Entry("m-account", -60, INR)
        );
        Transaction transaction = new Transaction(UUID.randomUUID(), "evt_1", entries, CREATED_AT);

        repository.save(transaction);

        assertEquals(entries, load(transaction.id()).entries());
    }

    @Test
    void multiCurrencyTransactionRoundTrips() {
        Transaction transaction = new Transaction(UUID.randomUUID(), "evt_fx", List.of(
                new Entry("customer:42", 8300, INR),
                new Entry("fx:pool", -8300, INR),
                new Entry("fx:pool", 100, USD),
                new Entry("merchant:7", -100, USD)
        ), CREATED_AT);

        repository.save(transaction);
        Transaction loaded = load(transaction.id());

        assertEquals(transaction, loaded);
        assertEquals(USD, loaded.entries().get(3).currency());
    }

    @Test
    void findByIdReturnsOnlyThatTransactionsEntries() {
        Transaction first = twoEntryTransaction("evt_1");
        Transaction second = new Transaction(UUID.randomUUID(), "evt_2", List.of(
                new Entry("customer:99", 700, USD),
                new Entry("merchant:1", -700, USD)
        ), CREATED_AT);

        repository.save(first);
        repository.save(second);

        assertEquals(first, load(first.id()));
        assertEquals(second, load(second.id()));
    }

    @Test
    void createdAtSurvivesRoundTripExactly() {
        Transaction transaction = twoEntryTransaction("evt_1");

        repository.save(transaction);

        assertEquals(CREATED_AT, load(transaction.id()).createdAt());
    }

    @Test
    void largeAmountsAreNotTruncated() {
        long big = Long.MAX_VALUE;
        Transaction transaction = new Transaction(UUID.randomUUID(), "evt_big", List.of(
                new Entry("a", big, INR),
                new Entry("b", -big, INR)
        ), CREATED_AT);

        repository.save(transaction);

        assertEquals(transaction, load(transaction.id()));
    }

    @Test
    void findByIdForUnknownIdReturnsEmpty() {
        assertTrue(repository.findById(UUID.randomUUID()).isEmpty());
    }

    @Test
    void duplicateIdempotencyKeyIsRejectedAndOriginalIsUntouched() {
        // ON CONFLICT DO NOTHING: save() reports false and writes neither the row nor its entries.
        Transaction original = new Transaction(UUID.randomUUID(), "evt_dup", List.of(
                new Entry("another:one", -1, USD),
                new Entry("someone:else", 1, USD)
        ), CREATED_AT);
        Transaction duplicate = new Transaction(UUID.randomUUID(), "evt_dup", List.of(
                new Entry("someone:else", 1, USD),
                new Entry("another:one", -1, USD)
        ), CREATED_AT);

        repository.save(original);
        assertFalse(repository.save(duplicate));

        assertEquals(1, countTransactions());
        assertEquals(0, countEntries(duplicate.id()));
        assertEquals(original, load(original.id()));
    }

    @Test
    void duplicateIdempotencyKeyWithDifferentEntriesOrderisRejectedAndOriginalIsUntouched() {
        // ON CONFLICT DO NOTHING: save() reports false and writes neither the row nor its entries.
        Transaction original = twoEntryTransaction("evt_dup");
        Transaction duplicate = new Transaction(UUID.randomUUID(), "evt_dup", List.of(
                new Entry("someone:else", 1, USD),
                new Entry("another:one", -1, USD)
        ), CREATED_AT);

        repository.save(original);
        assertFalse(repository.save(duplicate));

        assertEquals(1, countTransactions());
        assertEquals(0, countEntries(duplicate.id()));
        assertEquals(original, load(original.id()));
    }

    @Test
    void saveReturnsTrueForNewTransaction() {
        assertTrue(repository.save(twoEntryTransaction("evt_new")));
    }

    @Test
    void findByIdempotencyKeyReturnsSavedTransactionWithEntries() {
        Transaction transaction = twoEntryTransaction("evt_key");

        repository.save(transaction);

        assertEquals(Optional.of(transaction), repository.findByIdempotencyKey("evt_key"));
    }

    @Test
    void findByIdempotencyKeyForUnknownKeyReturnsEmpty() {
        repository.save(twoEntryTransaction("evt_present"));

        assertTrue(repository.findByIdempotencyKey("evt_absent").isEmpty());
    }

    @Test
    void findByIdempotencyKeyReturnsOnlyTheMatchingTransaction() {
        Transaction first = twoEntryTransaction("evt_1");
        Transaction second = new Transaction(UUID.randomUUID(), "evt_2", List.of(
                new Entry("customer:99", 700, USD),
                new Entry("merchant:1", -700, USD)
        ), CREATED_AT);

        repository.save(first);
        repository.save(second);

        assertEquals(Optional.of(first), repository.findByIdempotencyKey("evt_1"));
        assertEquals(Optional.of(second), repository.findByIdempotencyKey("evt_2"));
    }

    @Test
    void findByIdempotencyKeyReturnsOriginalAfterRejectedDuplicate() {
        Transaction original = twoEntryTransaction("evt_dup");
        Transaction duplicate = new Transaction(UUID.randomUUID(), "evt_dup", List.of(
                new Entry("someone:else", 1, USD),
                new Entry("another:one", -1, USD)
        ), CREATED_AT);

        repository.save(original);
        repository.save(duplicate);

        assertEquals(Optional.of(original), repository.findByIdempotencyKey("evt_dup"));
    }

    @Test
    void findByIdempotencyKeyIsCaseSensitive() {
        repository.save(twoEntryTransaction("evt_Case"));

        assertTrue(repository.findByIdempotencyKey("evt_case").isEmpty());
    }

    // --- helpers ---

    /** Loads a transaction that the test expects to exist. */
    private Transaction load(UUID id) {
        return repository.findById(id)
                .orElseThrow(() -> new AssertionError("no transaction with id " + id));
    }

    private static Transaction twoEntryTransaction(String idempotencyKey) {
        return new Transaction(UUID.randomUUID(), idempotencyKey, List.of(
                new Entry("provider:razorpay", 50000, INR),
                new Entry("customer:42", -50000, INR)
        ), CREATED_AT);
    }

    private long countTransactions() {
        return jdbcClient.sql("SELECT count(*) FROM transactions").query(Long.class).single();
    }

    private long countEntries(UUID transactionId) {
        return jdbcClient.sql("SELECT count(*) FROM entries WHERE transaction_id = :id")
                .param("id", transactionId)
                .query(Long.class).single();
    }
}
