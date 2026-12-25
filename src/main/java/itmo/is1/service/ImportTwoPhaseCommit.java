package itmo.is1.service;

import itmo.is1.entity.ImportOperation;
import itmo.is1.repository.ImportOperationRepository;
import itmo.is1.storage.ImportDecisionDelivery;
import itmo.is1.storage.ImportFileStorage;
import itmo.is1.storage.PendingImportFiles;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Logger;

import static itmo.is1.storage.PendingImportFiles.Decision;

/** Business-level two-phase protocol. PostgreSQL atomically commits its data and the decision. */
@ApplicationScoped
public class ImportTwoPhaseCommit {
    private enum FileVote { NOT_REQUESTED, UNCERTAIN, PREPARED }
    private static final Logger LOG = Logger.getLogger(ImportTwoPhaseCommit.class.getName());

    @Inject
    TransactionRunner transactions;
    @Inject
    PendingImportFiles journal;
    @Inject
    ImportFileStorage files;
    @Inject
    ImportDecisionDelivery delivery;
    @Inject
    ImportOperationRepository operations;
    @Inject
    ImportFailureDemo demo;

    public ImportOperation execute(ImportTrace trace, byte[] content, Function<String, ImportOperation> prepareDatabase) {
        String key = journal.reserve();
        trace.reserved(key);
        AtomicReference<FileVote> vote = new AtomicReference<>(FileVote.NOT_REQUESTED);
        ImportOperation result;
        try {
            result = transactions.serializableImport(trace, attempt -> {
                LOG.info(() -> "2PC | Фаза 1 PREPARE" + trace.fields() + " | попытка=" + attempt);
                journal.beginPrepare(key);
                ImportOperation prepared = prepareDatabase.apply(key);
                if (vote.get() != FileVote.PREPARED) {
                    vote.set(FileVote.UNCERTAIN);
                    files.prepare(trace, content);
                    vote.set(FileVote.PREPARED);
                    demo.afterFilePrepared(trace);
                }
                // Do not announce a global COMMIT until PostgreSQL has actually committed.
                journal.decideCommit(key);
                return prepared;
            });
        } catch (RuntimeException failure) {
            return resolveFailure(trace, vote.get(), failure);
        }
        trace.committed(result.getId());
        LOG.info(() -> "2PC | Решение COMMIT зафиксировано" + trace.fields());
        delivery.deliverOrRetry(trace, Decision.COMMIT);
        return result;
    }

    private ImportOperation resolveFailure(ImportTrace trace, FileVote vote, RuntimeException failure) {
        String key = trace.key();
        Decision decision;
        try {
            decision = journal.decideAbort(key, vote == FileVote.UNCERTAIN);
            if (decision == Decision.COMMIT || decision == Decision.ABSENT) {
                ImportOperation committed = operations.findByStorageKey(key);
                if (committed != null) {
                    trace.committed(committed.getId());
                    LOG.info(() -> "2PC | COMMIT подтверждён по истории" + trace.fields());
                    if (decision == Decision.COMMIT) {
                        delivery.deliverOrRetry(trace, decision);
                    }
                    return committed;
                }
                if (decision == Decision.COMMIT) {
                    throw new IllegalStateException("Не найдена зафиксированная операция импорта");
                }
            }
        } catch (RuntimeException resolutionFailure) {
            failure.addSuppressed(resolutionFailure);
            LOG.warning("2PC | Решение уточнит восстановление" + trace.fields());
            throw new ImportService.UnknownOutcome(failure);
        }

        LOG.info(() -> "2PC | Решение ABORT" + trace.fields());
        if (decision == Decision.ABORT && vote != FileVote.UNCERTAIN) {
            delivery.deliverOrRetry(trace, Decision.ABORT);
        }
        throw failure;
    }
}
