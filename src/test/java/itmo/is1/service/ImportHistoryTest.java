package itmo.is1.service;

import itmo.is1.dto.ImportOperationResponse;
import itmo.is1.dto.PersonImportRecord;
import itmo.is1.dto.PersonRequest.CoordinatesRequest;
import itmo.is1.dto.PersonRequest.LocationRequest;
import itmo.is1.entity.Color;
import itmo.is1.entity.ImportOperation;
import itmo.is1.entity.ImportStatus;
import itmo.is1.entity.Role;
import itmo.is1.entity.User;
import itmo.is1.security.CurrentUser;
import itmo.is1.storage.ImportFileStorage;
import itmo.is1.storage.PendingImportFiles;
import itmo.is1.storage.ImportDecisionDelivery;
import itmo.is1.storage.PendingImportFiles.Decision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.UUID;
import java.util.function.IntFunction;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ImportHistoryTest {

    private static final ZonedDateTime STARTED = ZonedDateTime.parse("2026-10-08T12:00:00+03:00");

    private InMemoryPersonRepository repository;
    private InMemoryImportOperationRepository operations;
    private CurrentUser currentUser;
    private DirectTransactionRunner transactions;
    private ImportService service;
    private boolean reservationExists = true;
    private boolean databaseOffline;
    private User alice;
    private User bob;
    private User admin;

    @BeforeEach
    void setUp() {
        repository = new InMemoryPersonRepository();
        operations = new InMemoryImportOperationRepository();
        alice = repository.addUser("alice");
        bob = repository.addUser("bob");
        admin = repository.addUser("admin");
        InMemoryPersonRepository.setField(admin, "role", Role.ADMIN);

        currentUser = new CurrentUser();
        transactions = new DirectTransactionRunner();
        PersonServiceUniquenessTest.RecordingEvent events = new PersonServiceUniquenessTest.RecordingEvent();
        UniquenessRules rules = new UniquenessRules();
        rules.repository = repository;

        PersonService personService = new PersonService();
        personService.repository = repository;
        personService.currentUser = currentUser;
        personService.changes = events;
        personService.uniqueness = rules;
        personService.transactions = transactions;
        personService.journal = new TestChangeLog(repository, currentUser).service;

        service = new ImportService();
        service.personService = personService;
        service.personRepository = repository;
        service.operations = operations;
        service.currentUser = currentUser;
        service.coordinator = new ImportTwoPhaseCommit();
        service.coordinator.demo = new ImportFailureDemo(null);
        service.coordinator.transactions = transactions;
        service.coordinator.operations = operations;
        service.changes = events;
        service.coordinator.journal = new PendingImportFiles() {
            @Override
            public String reserve() {
                return "imports/test";
            }

            @Override
            public void beginPrepare(String key) {
                assertEquals("imports/test", key);
            }

            @Override
            public void decideCommit(String key) {}

            @Override
            public Decision decideAbort(String key, boolean uncertainUpload) {
                if (databaseOffline) {
                    throw new IllegalStateException("Нет соединения с PostgreSQL");
                }
                return reservationExists ? Decision.ABORT : Decision.COMMIT;
            }
        };
        service.coordinator.delivery = new ImportDecisionDelivery() {
            @Override
            public void deliverOrRetry(ImportTrace context, Decision decision) {}
        };
        service.coordinator.files = new ImportFileStorage() {
            @Override
            public void prepare(ImportTrace context, byte[] bytes) {
                String key = context.key();
                assertEquals(1, transactions.calls);
                assertEquals(key, operations.saved.get(0).getStorageKey());
                assertArrayEquals(new byte[]{1, 2}, bytes);
            }
        };
    }

    private void as(User user) {
        currentUser.setUsername(user.getUsername());
    }

    private static PersonImportRecord record(String name, String x) {
        return new PersonImportRecord(name, new CoordinatesRequest(x, "1"), null, Color.BLACK,
                new LocationRequest(x, "1", "1"), "170", null);
    }

    private void history(User user, ImportStatus status) {
        operations.save(status == ImportStatus.SUCCESS
                ? ImportOperation.success(user, 1, "f.json", null, STARTED)
                : ImportOperation.failure(user, "ошибка", "f.json", null, STARTED));
    }

    @Test
    void successfulImportIsRecordedWithAddedCountInSameTransaction() {
        as(alice);

        ImportOperation operation = service.importRecords(new ImportTrace(UUID.randomUUID()),
                List.of(record("A", "1"), record("B", "2")), "persons.json", new byte[]{1, 2}, STARTED);

        assertEquals(ImportStatus.SUCCESS, operation.getStatus());
        assertEquals(2, operation.getAddedCount());
        assertEquals(alice, operation.getUser());
        assertEquals("persons.json", operation.getFileName());
        assertEquals("imports/test", operation.getStorageKey());
        assertNull(operation.getErrorMessage());
        assertEquals(List.of(operation), operations.saved);
        assertEquals(2, repository.persons.size());
        assertEquals(1, transactions.calls, "объекты и запись истории — в одной SERIALIZABLE-транзакции");
    }

    private void loseCommitAcknowledgement(boolean loseDatabaseConnection) {
        as(alice);
        transactions = new DirectTransactionRunner() {
            @Override
            public <T> T serializableImport(ImportTrace context, IntFunction<T> work) {
                super.serializableImport(context, work);
                reservationExists = false;
                databaseOffline = loseDatabaseConnection;
                throw new IllegalStateException("Потерян ответ на COMMIT");
            }
        };
        service.coordinator.transactions = transactions;
    }

    @Test
    void committedImportIsReturnedWhenCommitAcknowledgementIsLost() {
        loseCommitAcknowledgement(false);
        ImportOperation result = service.importRecords(new ImportTrace(UUID.randomUUID()), List.of(record("A", "1")), "a.json", new byte[]{1, 2}, STARTED);
        assertEquals(ImportStatus.SUCCESS, result.getStatus());
        assertEquals(List.of(result), operations.saved);
    }

    @Test
    void reportsUnknownOutcomeWhenCommitCannotBeChecked() {
        loseCommitAcknowledgement(true);
        assertThrows(ImportService.UnknownOutcome.class, () ->
                service.importRecords(new ImportTrace(UUID.randomUUID()), List.of(record("A", "1")), "a.json", new byte[]{1, 2}, STARTED));
        assertEquals(1, operations.saved.size());
        assertEquals(ImportStatus.SUCCESS, operations.saved.get(0).getStatus());
    }

    @Test
    void failedImportCreatesNoObjectsAndIsRecordedWithoutCount() {
        as(alice);
        ImportException error = assertThrows(ImportException.class, () -> service.importRecords(new ImportTrace(UUID.randomUUID()),
                List.of(record("A", "1"), record("", "2")), "bad.json", new byte[]{1, 2}, STARTED));
        assertTrue(operations.saved.isEmpty(), "запись SUCCESS не должна появиться");
        assertTrue(repository.persons.isEmpty(), "ни один объект не создан");

        ImportOperation failure = service.recordFailure(error, "bad.json", STARTED);

        assertEquals(ImportStatus.FAILED, failure.getStatus());
        assertNull(failure.getAddedCount(), "число объектов — только у успешных операций");
        assertEquals(alice, failure.getUser());
        assertNull(failure.getStorageKey());
        assertTrue(failure.getErrorMessage().contains("Запись №2: Имя не может быть пустым"),
                failure.getErrorMessage());
    }

    @Test
    void userSeesOnlyOwnOperations() {
        history(alice, ImportStatus.SUCCESS);
        history(bob, ImportStatus.SUCCESS);
        history(alice, ImportStatus.FAILED);
        history(admin, ImportStatus.SUCCESS);
        as(alice);

        List<ImportOperation> visible = service.history(0, 10);

        assertEquals(List.of(3, 1), visible.stream().map(ImportOperation::getId).toList(), "свои, новые первыми");
        assertEquals(2, service.historyTotal());
        assertFalse(service.isCurrentUserAdmin());
    }

    @Test
    void adminSeesOperationsOfAllUsers() {
        history(alice, ImportStatus.SUCCESS);
        history(bob, ImportStatus.FAILED);
        history(alice, ImportStatus.SUCCESS);
        as(admin);

        List<ImportOperation> visible = service.history(0, 10);

        assertEquals(List.of(3, 2, 1), visible.stream().map(ImportOperation::getId).toList());
        assertEquals(3, service.historyTotal());
        assertTrue(service.isCurrentUserAdmin());
    }

    @Test
    void historyIsPaged() {
        for (int i = 0; i < 5; i++) {
            history(bob, ImportStatus.SUCCESS);
        }
        as(bob);

        assertEquals(List.of(3, 2), service.history(1, 2).stream().map(ImportOperation::getId).toList());
        assertEquals(5, service.historyTotal());
    }

    @Test
    void responseContainsRequiredFields() {
        ImportOperation ok = operations.save(ImportOperation.success(alice, 7, "ok.json", null, STARTED));
        ImportOperation failed = operations.save(ImportOperation.failure(bob, "ошибка", "bad.json", "imports/failed", STARTED));

        ImportOperationResponse okResponse = ImportOperationResponse.of(ok);
        assertEquals(ok.getId(), okResponse.id());
        assertEquals(ImportStatus.SUCCESS, okResponse.status());
        assertEquals("alice", okResponse.username());
        assertEquals(7, okResponse.addedCount());
        assertFalse(okResponse.fileAvailable());

        ImportOperationResponse failedResponse = ImportOperationResponse.of(failed);
        assertEquals(ImportStatus.FAILED, failedResponse.status());
        assertEquals("bob", failedResponse.username());
        assertNull(failedResponse.addedCount());
        assertEquals("ошибка", failedResponse.errorMessage());
        assertTrue(failedResponse.fileAvailable());
    }

    @Test
    void onlyOwnerAndAdminMayReadAnArchivedFile() {
        ImportOperation archived = operations.save(
                ImportOperation.failure(alice, "ошибка", "original.json", "imports/file", STARTED));
        ImportOperation legacy = operations.save(
                ImportOperation.success(alice, 1, "legacy.json", null, STARTED));
        byte[] content = {1, 2, 3};
        AtomicInteger storageReads = new AtomicInteger();
        service.files = new ImportFileStorage() {
            @Override
            public byte[] read(ImportTrace context) {
                String key = context.key();
                assertEquals("imports/file", key);
                storageReads.incrementAndGet();
                return content;
            }
        };

        as(bob);
        assertEquals(404, assertThrows(ApiException.class, () -> service.download(archived.getId())).getStatus());
        as(alice);
        assertEquals(404, assertThrows(ApiException.class, () -> service.download(legacy.getId())).getStatus());
        assertEquals(0, storageReads.get());
        assertEquals("original.json", service.download(archived.getId()).fileName());
        as(admin);
        assertArrayEquals(content, service.download(archived.getId()).content());
        assertEquals(2, storageReads.get());
    }
}
