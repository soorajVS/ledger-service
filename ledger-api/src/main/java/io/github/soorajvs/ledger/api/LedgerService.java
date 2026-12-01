package io.github.soorajvs.ledger.api;

import io.github.soorajvs.ledger.core.Transaction;
import org.springframework.stereotype.Service;

import java.util.NoSuchElementException;
import java.util.Optional;

@Service
public class LedgerService {

    private final TransactionRepository transactionRepository;
    public LedgerService(TransactionRepository transactionRepository) {
        this.transactionRepository = transactionRepository;
    }

    /**
     *  save() is atomic on its own, and the lookup afterwards only reads committed data.
     *  Adding @Transactional would also work with Postgres's default READ COMMITTED isolation.
     *  It would break under REPEATABLE READ, though: the snapshot is taken at the start of the transaction,
     *  so the lookup might not see the row from the other pod that caused the conflict.
     * @param transaction
     * @return
     */
    public RecordResult record(Transaction transaction) {
        if(!transactionRepository.save(transaction)){
            Optional<Transaction> existingTransactionOptional = transactionRepository
                    .findByIdempotencyKey(transaction.idempotencyKey());
            Transaction existingTransaction = existingTransactionOptional
                    .orElseThrow(() ->
                            new IllegalStateException("No transaction with idempotency key " + transaction.idempotencyKey()));
                if(!existingTransaction.entries().equals(transaction.entries())){
                    throw new IdempotencyConflictException(transaction.idempotencyKey());
                }
                return new RecordResult.Duplicate(existingTransaction);

        }
        return new RecordResult.Created(transaction);
    }
}
