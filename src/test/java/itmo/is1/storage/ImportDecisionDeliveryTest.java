package itmo.is1.storage;

import itmo.is1.service.ImportTrace;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

import static itmo.is1.storage.PendingImportFiles.Decision;
import static org.junit.jupiter.api.Assertions.*;

class ImportDecisionDeliveryTest {
    private static final String KEY = "imports/test";
    private final ImportDecisionDelivery delivery = new ImportDecisionDelivery();
    private final List<String> events = new ArrayList<>();
    private boolean storageDown;
    private boolean databaseDown;

    record Failure(Decision decision, boolean storageDown, boolean databaseDown) {}

    @BeforeEach
    void configure() {
        delivery.files = new ImportFileStorage() {
            @Override
            public void commit(ImportTrace trace) {
                assertEquals(KEY, trace.key());
                if (storageDown) throw new IllegalStateException("S3 offline");
                events.add("commit");
            }

            @Override
            public void delete(ImportTrace trace) {
                assertEquals(KEY, trace.key());
                if (storageDown) throw new IllegalStateException("S3 offline");
                events.add("abort");
            }
        };
        delivery.journal = new PendingImportFiles() {
            @Override
            public void acknowledge(String key, Decision decision) {
                assertEquals(KEY, key);
                if (databaseDown) throw new IllegalStateException("PostgreSQL offline");
                events.add("ack-" + decision);
            }
        };
    }

    static Stream<Failure> failures() {
        return Stream.of(Decision.COMMIT, Decision.ABORT)
                .flatMap(decision -> Stream.of(new Failure(decision, true, false),
                        new Failure(decision, false, true), new Failure(decision, true, true)));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void retryAfterFailurePreservesDecisionAndAcknowledgesOnlyOnSuccess(Failure failure) {
        storageDown = failure.storageDown();
        databaseDown = failure.databaseDown();
        delivery.deliverOrRetry(ImportTrace.forKey(KEY), failure.decision());
        assertTrue(events.stream().noneMatch(event -> event.startsWith("ack-")));
        assertEquals(storageDown ? 0 : 1, events.size());

        storageDown = databaseDown = false;
        delivery.deliver(ImportTrace.forKey(KEY), failure.decision());
        String action = failure.decision() == Decision.COMMIT ? "commit" : "abort";
        assertEquals(failure.storageDown() ? List.of(action, "ack-" + failure.decision())
                : List.of(action, action, "ack-" + failure.decision()), events);
    }

    @ParameterizedTest
    @EnumSource(value = Decision.class, names = {"PREPARING", "ABSENT"})
    void refusesToDeliverWhenNoDecisionExists(Decision decision) {
        assertThrows(IllegalArgumentException.class, () -> delivery.deliver(ImportTrace.forKey(KEY), decision));
        assertTrue(events.isEmpty());
    }

    @ParameterizedTest
    @EnumSource(value = Decision.class, names = {"COMMIT", "ABORT"})
    void duplicateDeliveryRepeatsSameAction(Decision decision) {
        delivery.deliver(ImportTrace.forKey(KEY), decision);
        delivery.deliver(ImportTrace.forKey(KEY), decision);
        String action = decision == Decision.COMMIT ? "commit" : "abort";
        assertEquals(List.of(action, "ack-" + decision, action, "ack-" + decision), events);
    }

    @ParameterizedTest
    @EnumSource(Decision.class)
    void recoveryUsesPersistedDecisionOnly(Decision decision) {
        ImportFileRecovery recovery = new ImportFileRecovery();
        recovery.delivery = delivery;
        recovery.journal = new PendingImportFiles() {
            @Override public List<String> recoverable() { return List.of(KEY); }
            @Override public Decision decideExpired(String key) { return decision; }
        };
        recovery.recover();
        assertEquals(switch (decision) {
            case COMMIT -> List.of("commit", "ack-COMMIT");
            case ABORT -> List.of("abort", "ack-ABORT");
            default -> List.of();
        }, events);
    }

    @Test
    void recoveryContinuesAfterJournalFailureForOneKey() {
        ImportFileRecovery recovery = new ImportFileRecovery();
        recovery.delivery = delivery;
        recovery.journal = new PendingImportFiles() {
            @Override public List<String> recoverable() { return List.of("broken", KEY); }
            @Override public Decision decideExpired(String key) {
                if (key.equals("broken")) throw new IllegalStateException();
                return Decision.COMMIT;
            }
        };
        recovery.recover();
        assertEquals(List.of("commit", "ack-COMMIT"), events);
    }
}
