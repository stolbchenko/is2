package itmo.is1.service;

import itmo.is1.entity.ImportOperation;
import itmo.is1.entity.User;
import itmo.is1.storage.ImportDecisionDelivery;
import itmo.is1.storage.ImportFileStorage;
import itmo.is1.storage.PendingImportFiles;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.function.IntFunction;

import static itmo.is1.storage.PendingImportFiles.Decision;
import static org.junit.jupiter.api.Assertions.*;

class ImportTwoPhaseCommitTest {
    private static final String KEY = "imports/test";
    private static final byte[] CONTENT = {0, 1, -1, 13, 10};
    private final ImportTwoPhaseCommit coordinator = new ImportTwoPhaseCommit();
    private final InMemoryImportOperationRepository operations = new InMemoryImportOperationRepository();
    private final List<String> trace = new ArrayList<>();
    private Decision durable = Decision.ABSENT;
    private Decision uncommitted;
    private ImportOperation prepared;
    private byte[] object;
    private boolean committedTag;
    private boolean deferred;
    private int uploads;
    private int attempts;
    private boolean retryOnce;
    private Fault fault = Fault.NONE;

    enum Fault {
        NONE, RESERVE, LOCK, DATABASE_PREPARE, PUT_BEFORE, PUT_AFTER, DECISION,
        COMMIT_REJECTED, COMMIT_ACK_LOST, COMMIT_ACK_AND_DB_LOST,
        COMMIT_WITH_PHASE_TWO_LOST, ABORT_WITH_PHASE_TWO_LOST
    }

    @BeforeEach
    void configure() {
        coordinator.operations = operations;
        coordinator.demo = new ImportFailureDemo(null);
        coordinator.journal = new PendingImportFiles() {
            @Override
            public String reserve() {
                failAt(Fault.RESERVE);
                durable = Decision.PREPARING;
                trace.add("reserve");
                return KEY;
            }

            @Override
            public void beginPrepare(String key) {
                assertEquals(KEY, key);
                failAt(Fault.LOCK);
                assertEquals(Decision.PREPARING, durable);
                trace.add("lock");
            }

            @Override
            public void decideCommit(String key) {
                failAt(Fault.DECISION);
                trace.add("vote-db");
                uncommitted = Decision.COMMIT;
            }

            @Override
            public Decision decideAbort(String key, boolean uncertainUpload) {
                failAt(Fault.COMMIT_ACK_AND_DB_LOST);
                if (durable == Decision.PREPARING) {
                    durable = Decision.ABORT;
                    deferred = uncertainUpload;
                    trace.add("abort-decision");
                }
                return durable;
            }
        };
        coordinator.transactions = new TransactionRunner() {
            @Override
            public <T> T serializableImport(ImportTrace context, IntFunction<T> work) {
                attempts++;
                T result = work.apply(attempts);
                if (retryOnce) {
                    // SQL serialization rollback and normal retry with the same reservation.
                    attempts++;
                    uncommitted = null;
                    result = work.apply(attempts);
                }
                failAt(Fault.COMMIT_REJECTED);
                failAt(Fault.ABORT_WITH_PHASE_TWO_LOST);
                durable = uncommitted;
                operations.save(prepared);
                trace.add("db-commit");
                failAt(Fault.COMMIT_ACK_LOST);
                failAt(Fault.COMMIT_ACK_AND_DB_LOST);
                return result;
            }
        };
        coordinator.files = new ImportFileStorage() {
            @Override
            public void prepare(ImportTrace context, byte[] bytes) {
                String key = context.key();
                assertEquals(KEY, key);
                assertEquals(Decision.PREPARING, durable);
                uploads++;
                failAt(Fault.PUT_BEFORE);
                object = bytes.clone();
                trace.add("vote-s3");
                failAt(Fault.PUT_AFTER);
            }
        };
        coordinator.delivery = new ImportDecisionDelivery() {
            @Override
            public void deliverOrRetry(ImportTrace context, Decision decision) {
                assertEquals(decision, durable);
                trace.add("deliver-" + decision);
                if (fault == Fault.COMMIT_WITH_PHASE_TWO_LOST || fault == Fault.ABORT_WITH_PHASE_TWO_LOST) {
                    return;
                }
                if (decision == Decision.COMMIT) {
                    committedTag = true;
                } else {
                    object = null;
                }
                durable = Decision.ABSENT;
            }
        };
    }

    private void failAt(Fault point) {
        if (fault == point) {
            throw new IllegalStateException(point.name());
        }
    }

    private ImportOperation execute(byte[] bytes) {
        return coordinator.execute(new ImportTrace(UUID.randomUUID()), bytes, key -> {
            failAt(Fault.DATABASE_PREPARE);
            trace.add("prepare-db");
            prepared = ImportOperation.success(new User(), 1, "test.json", key, ZonedDateTime.now());
            return prepared;
        });
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 1, 5, 1024, 65536, 5242880})
    void commitsOnlyAfterBothVotesAndPreservesBytes(int size) {
        byte[] bytes = new byte[size];
        if (size > 0) bytes[size - 1] = -1;
        ImportOperation result = execute(bytes);
        assertSame(prepared, result);
        assertEquals(List.of("reserve", "lock", "prepare-db", "vote-s3", "vote-db", "db-commit",
                "deliver-COMMIT"), trace);
        assertArrayEquals(bytes, object);
        assertTrue(committedTag);
        assertEquals(1, operations.saved.size());
        assertEquals(Decision.ABSENT, durable);
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"RESERVE", "LOCK", "DATABASE_PREPARE", "PUT_BEFORE",
            "PUT_AFTER", "DECISION", "COMMIT_REJECTED", "ABORT_WITH_PHASE_TWO_LOST"})
    void failuresNeverCommitDatabaseOrDeliverCommit(Fault failure) {
        fault = failure;
        assertThrows(IllegalStateException.class, () -> execute(CONTENT));
        assertTrue(operations.saved.isEmpty());
        assertFalse(committedTag);
        assertFalse(trace.contains("deliver-COMMIT"));
        if (failure == Fault.RESERVE) {
            assertEquals(Decision.ABSENT, durable);
            assertEquals(0, attempts);
        } else if (failure == Fault.PUT_BEFORE || failure == Fault.PUT_AFTER) {
            assertEquals(Decision.ABORT, durable);
            assertTrue(deferred);
            assertFalse(trace.contains("deliver-ABORT"));
        } else if (failure == Fault.ABORT_WITH_PHASE_TWO_LOST) {
            assertEquals(Decision.ABORT, durable);
            assertArrayEquals(CONTENT, object);
        } else {
            assertEquals(Decision.ABSENT, durable);
            assertNull(object);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"NONE", "DECISION", "COMMIT_REJECTED",
            "COMMIT_ACK_LOST", "COMMIT_ACK_AND_DB_LOST", "COMMIT_WITH_PHASE_TWO_LOST"})
    void phaseTwoUsesOnlyDurableDecision(Fault failure) {
        fault = failure;
        if (failure == Fault.NONE || failure == Fault.COMMIT_ACK_LOST || failure == Fault.COMMIT_WITH_PHASE_TWO_LOST) {
            assertNotNull(execute(CONTENT));
            assertEquals(1, operations.saved.size());
            assertArrayEquals(CONTENT, object);
            assertFalse(trace.contains("deliver-ABORT"));
            assertEquals(failure != Fault.COMMIT_WITH_PHASE_TWO_LOST, committedTag);
        } else if (failure == Fault.COMMIT_ACK_AND_DB_LOST) {
            assertThrows(ImportService.UnknownOutcome.class, () -> execute(CONTENT));
            assertEquals(Decision.COMMIT, durable);
            assertEquals(1, operations.saved.size());
            assertArrayEquals(CONTENT, object);
            assertFalse(trace.contains("deliver-ABORT"));
        } else {
            assertThrows(IllegalStateException.class, () -> execute(CONTENT));
            assertEquals(Decision.ABSENT, durable);
            assertTrue(operations.saved.isEmpty());
            assertNull(object);
        }
    }

    @ParameterizedTest
    @EnumSource(value = Fault.class, names = {"NONE", "COMMIT_REJECTED", "COMMIT_ACK_LOST",
            "COMMIT_ACK_AND_DB_LOST", "COMMIT_WITH_PHASE_TWO_LOST", "ABORT_WITH_PHASE_TWO_LOST"})
    void serializationRetryReusesPreparedFile(Fault failure) {
        fault = failure;
        retryOnce = true;
        try {
            execute(CONTENT);
            assertTrue(List.of(Fault.NONE, Fault.COMMIT_ACK_LOST, Fault.COMMIT_WITH_PHASE_TWO_LOST).contains(failure));
        } catch (RuntimeException e) {
            assertTrue(List.of(Fault.COMMIT_REJECTED, Fault.COMMIT_ACK_AND_DB_LOST,
                    Fault.ABORT_WITH_PHASE_TWO_LOST).contains(failure), e.toString());
        }
        assertEquals(2, attempts);
        assertEquals(1, uploads);
        assertTrue(operations.saved.size() <= 1);
    }

    @Test
    void lostJournalEntryWithCommittedHistoryReturnsCommittedOperation() {
        coordinator.journal = new PendingImportFiles() {
            @Override public String reserve() { return KEY; }
            @Override public void beginPrepare(String key) { durable = Decision.PREPARING; }
            @Override public void decideCommit(String key) { uncommitted = Decision.COMMIT; }
            @Override public Decision decideAbort(String key, boolean uncertain) { return Decision.ABSENT; }
        };
        fault = Fault.COMMIT_ACK_LOST;
        assertNotNull(execute(CONTENT));
        assertFalse(trace.contains("deliver-ABORT"));
    }
}
