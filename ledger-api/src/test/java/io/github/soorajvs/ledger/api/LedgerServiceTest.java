package io.github.soorajvs.ledger.api;

import io.github.soorajvs.ledger.api.RecordResult.Created;
import io.github.soorajvs.ledger.api.RecordResult.Duplicate;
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
import java.util.concurrent.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end tests for the idempotent record() flow, against a real Postgres (Testcontainers).
 * Not @Transactional for the same reason as TransactionRepositoryTest: save() must really commit.
 */
@Import(TestcontainersConfiguration.class)
@SpringBootTest
class LedgerServiceTest {

    private static final Currency INR = Currency.getInstance("INR");
    private static final Currency USD = Currency.getInstance("USD");
    private static final Instant CREATED_AT = Instant.parse("2026-03-10T10:00:00.123456Z");
    private static final Instant LATER = Instant.parse("2026-03-10T10:05:00.654321Z");

    @Autowired
    private LedgerService service;

    @Autowired
    private TransactionRepository repository;

    @Autowired
    private JdbcClient jdbcClient;

    @BeforeEach
    void cleanTables() {
        jdbcClient.sql("TRUNCATE entries, transactions").update();
    }

    @Test
    void newTransactionIsCreatedAndPersisted() {
        Transaction transaction = twoEntryTransaction(UUID.randomUUID(), "evt_1", CREATED_AT);

        RecordResult result = service.record(transaction);

        Created created = assertInstanceOf(Created.class, result);
        assertEquals(transaction, created.transaction());
        assertEquals(Optional.of(transaction), repository.findById(transaction.id()));
    }

    @Test
    void retryWithSameKeyAndEntriesReturnsDuplicateHoldingTheOriginal() {
        // A retried webhook: same key and entries, but a fresh id and createdAt were minted for it.
        Transaction original = twoEntryTransaction(UUID.randomUUID(), "evt_retry", CREATED_AT);
        Transaction retry = twoEntryTransaction(UUID.randomUUID(), "evt_retry", LATER);

        service.record(original);
        RecordResult result = service.record(retry);

        Duplicate duplicate = assertInstanceOf(Duplicate.class, result);
        assertEquals(original, duplicate.transaction());   // the stored one, not the retry
        assertEquals(1, countTransactions());
        assertTrue(repository.findById(retry.id()).isEmpty());
    }

    @Test
    void sameKeyWithDifferentEntriesIsAConflict() {
        Transaction original = twoEntryTransaction(UUID.randomUUID(), "evt_clash", CREATED_AT);
        Transaction clash = new Transaction(UUID.randomUUID(), "evt_clash", List.of(
                new Entry("someone:else", 1, USD),
                new Entry("another:one", -1, USD)
        ), CREATED_AT);

        service.record(original);

        assertThrows(IdempotencyConflictException.class, () -> service.record(clash));
        assertEquals(1, countTransactions());
        assertEquals(Optional.of(original), repository.findById(original.id()));
    }

    @Test
    void sameKeyWithDifferentAmountIsAConflict() {
        Transaction original = twoEntryTransaction(UUID.randomUUID(), "evt_amt", CREATED_AT);
        Transaction clash = new Transaction(UUID.randomUUID(), "evt_amt", List.of(
                new Entry("provider:razorpay", 50001, INR),
                new Entry("customer:42", -50001, INR)
        ), CREATED_AT);

        service.record(original);

        assertThrows(IdempotencyConflictException.class, () -> service.record(clash));
    }

    @Test
    void differentKeysAreIndependent() {
        Transaction first = twoEntryTransaction(UUID.randomUUID(), "evt_a", CREATED_AT);
        Transaction second = twoEntryTransaction(UUID.randomUUID(), "evt_b", CREATED_AT);

        assertInstanceOf(Created.class, service.record(first));
        assertInstanceOf(Created.class, service.record(second));
        assertEquals(2, countTransactions());
    }

    @Test
    void concurrentRecordsWithSameKeyProduceExactlyOneCreated() throws Exception {
        int threads = 8;
        String key = "evt_race";
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<Future<RecordResult>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                Transaction attempt = twoEntryTransaction(UUID.randomUUID(), key, CREATED_AT);
                futures.add(pool.submit(() -> {
                    start.await();
                    return service.record(attempt);
                }));
            }
            start.countDown();

            List<RecordResult> results = new ArrayList<>();
            for (Future<RecordResult> f : futures) {
                results.add(f.get(30, TimeUnit.SECONDS));
            }

            List<RecordResult> created = results.stream().filter(r -> r instanceof Created).toList();
            assertEquals(1, created.size());
            Transaction winner = created.getFirst().transaction();
            for (RecordResult r : results) {
                assertEquals(winner, r.transaction());   // every loser sees the winner
            }
            assertEquals(1, countTransactions());
            assertEquals(2, countEntries());
        } finally {
            pool.shutdownNow();
        }
    }

    // --- helpers ---

    private static Transaction twoEntryTransaction(UUID id, String idempotencyKey, Instant createdAt) {
        return new Transaction(id, idempotencyKey, List.of(
                new Entry("provider:razorpay", 50000, INR),
                new Entry("customer:42", -50000, INR)
        ), createdAt);
    }

    private long countTransactions() {
        return jdbcClient.sql("SELECT count(*) FROM transactions").query(Long.class).single();
    }

    private long countEntries() {
        return jdbcClient.sql("SELECT count(*) FROM entries").query(Long.class).single();
    }
}
