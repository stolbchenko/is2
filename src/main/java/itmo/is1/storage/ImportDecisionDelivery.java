package itmo.is1.storage;

import itmo.is1.service.ImportTrace;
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

    public void deliver(ImportTrace trace, Decision decision) {
        switch (decision) {
            case COMMIT -> files.commit(trace);
            case ABORT -> files.delete(trace);
            default -> throw new IllegalArgumentException("Для второй фазы необходимо решение");
        }
        journal.acknowledge(trace.key(), decision);
        LOG.info(() -> "2PC | Фаза 2 завершена | решение=" + decision + trace.fields());
    }

    public void deliverOrRetry(ImportTrace trace, Decision decision) {
        try {
            deliver(trace, decision);
        } catch (RuntimeException e) {
            LOG.warning("2PC | Фаза 2 будет повторена | решение=" + decision + trace.fields()
                    + " | ошибка=" + e.getClass().getSimpleName());
        }
    }
}
