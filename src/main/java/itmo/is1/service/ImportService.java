package itmo.is1.service;

import itmo.is1.dto.PersonImportRecord;
import itmo.is1.entity.ImportOperation;
import itmo.is1.entity.Person;
import itmo.is1.entity.User;
import itmo.is1.repository.ImportOperationRepository;
import itmo.is1.repository.PersonRepository;
import itmo.is1.security.CurrentUser;
import itmo.is1.storage.ImportFileStorage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Event;
import jakarta.inject.Inject;
import jakarta.transaction.Transactional;
import jakarta.transaction.Transactional.TxType;

import java.time.ZonedDateTime;
import java.util.List;
import java.util.logging.Logger;

@ApplicationScoped
public class ImportService {

    public static final class UnknownOutcome extends RuntimeException {
        UnknownOutcome(Throwable cause) {
            super("Не удалось подтвердить результат импорта. Проверьте историю операций", cause);
        }
    }

    private static final int MAX_ERROR_LENGTH = 4000;
    private static final Logger LOG = Logger.getLogger(ImportService.class.getName());

    @Inject
    PersonService personService;

    @Inject
    PersonRepository personRepository;

    @Inject
    ImportOperationRepository operations;

    @Inject
    CurrentUser currentUser;

    @Inject
    Event<PersonChangedEvent> changes;

    @Inject
    ImportFileStorage files;

    @Inject
    ImportTwoPhaseCommit coordinator;

    public void logStart(ImportTrace trace, String fileName) {
        User user = requireCurrentUser();
        String safeName = fileName == null ? "—" : fileName.replaceAll("[\\p{Cntrl}\\p{Zl}\\p{Zp}|]", "_");
        LOG.info(() -> "IMPORT | Начало" + trace.fields() + " | userId=" + user.getId() + " | файл=" + safeName);
    }

    public ImportOperation importRecords(ImportTrace trace, List<PersonImportRecord> records, String fileName,
                                         byte[] content, ZonedDateTime startedAt) {
        return coordinator.execute(trace, content, key -> {
            List<Person> created = personService.importAll(records);
            return operations.save(
                    ImportOperation.success(requireCurrentUser(), created.size(), fileName, key, startedAt));
        });
    }

    @Transactional(TxType.REQUIRES_NEW)
    public ImportOperation recordFailure(ImportException error, String fileName, ZonedDateTime startedAt) {
        ImportOperation operation = operations.save(
                ImportOperation.failure(requireCurrentUser(), describe(error), fileName, null, startedAt));
        changes.fire(PersonChangedEvent.importFailed());
        return operation;
    }

    public List<ImportOperation> history(int page, int size) {
        return operations.findPage(visibleOwner(), page * size, size);
    }

    public long historyTotal() {
        return operations.count(visibleOwner());
    }

    public boolean isCurrentUserAdmin() {
        return requireCurrentUser().isAdmin();
    }

    public Download download(Integer id) {
        User user = requireCurrentUser();
        ImportOperation operation = operations.find(id);
        if (operation == null || operation.getStorageKey() == null
                || (!user.isAdmin() && !user.getId().equals(operation.getUser().getId()))) {
            throw ApiException.notFound("file", "Файл импорта не найден");
        }
        ImportTrace trace = ImportTrace.forKey(operation.getStorageKey());
        trace.committed(operation.getId());
        return new Download(operation.getFileName(), files.read(trace));
    }

    public record Download(String fileName, byte[] content) {
    }

    private User visibleOwner() {
        User user = requireCurrentUser();
        return user.isAdmin() ? null : user;
    }

    private User requireCurrentUser() {
        User user = personRepository.findUserByUsername(currentUser.getUsername());
        if (user == null) {
            throw ApiException.validation("owner", "Текущий пользователь не найден");
        }
        return user;
    }

    static String describe(ImportException error) {
        StringBuilder text = new StringBuilder(error.getMessage());
        for (String detail : error.getErrors()) {
            text.append('\n').append(detail);
        }
        return text.length() <= MAX_ERROR_LENGTH
                ? text.toString()
                : text.substring(0, MAX_ERROR_LENGTH - 1) + "…";
    }
}
