package itmo.is1.storage;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.logging.Logger;

import static itmo.is1.storage.PendingImportFiles.Decision;

/** Phase two. The S3 operations and the acknowledgement can safely be repeated. */
@ApplicationScoped
public class ImportDecisionDelivery {
    private static final Logger LOG = Logger.getLogger(ImportDecisionDelivery.class.getName());

    @Inject
    ImportFileStorage files;

    @Inject
    PendingImportFiles journal;

    public void deliver(String key, Decision decision) {
        switch (decision) {
            case COMMIT -> files.commit(key);
            case ABORT -> files.delete(key);
            default -> throw new IllegalArgumentException("Для второй фазы необходимо решение");
        }
        journal.acknowledge(key, decision);
        LOG.info(() -> "2PC | Фаза 2 завершена | решение=" + decision + " | ключ=" + key);
    }

    public void deliverOrRetry(String key, Decision decision) {
        try {
            deliver(key, decision);
        } catch (RuntimeException e) {
            LOG.warning("2PC | Фаза 2 будет повторена | решение=" + decision + " | ключ=" + key
                    + " | ошибка=" + e.getClass().getSimpleName());
        }
    }
}
