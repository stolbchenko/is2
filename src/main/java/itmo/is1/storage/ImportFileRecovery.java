package itmo.is1.storage;

import itmo.is1.service.ImportTrace;
import jakarta.ejb.Schedule;
import jakarta.ejb.Singleton;
import jakarta.ejb.TransactionAttribute;
import jakarta.ejb.TransactionAttributeType;
import jakarta.inject.Inject;

import java.util.List;
import java.util.logging.Logger;

import static itmo.is1.storage.PendingImportFiles.Decision;

@Singleton
public class ImportFileRecovery {
    private static final Logger LOG = Logger.getLogger(ImportFileRecovery.class.getName());

    @Inject
    PendingImportFiles journal;
    @Inject
    ImportDecisionDelivery delivery;

    @Schedule(hour = "*", minute = "*", second = "*/15", persistent = false)
    @TransactionAttribute(TransactionAttributeType.NOT_SUPPORTED)
    public void recover() {
        List<String> keys;
        try {
            keys = journal.recoverable();
        } catch (RuntimeException e) {
            LOG.warning("2PC | Журнал восстановления недоступен, повтор через 15 секунд | ошибка=" + e.getClass().getSimpleName());
            return;
        }
        for (String key : keys) {
            try {
                Decision decision = journal.decideExpired(key);
                if (decision == Decision.COMMIT || decision == Decision.ABORT) {
                    delivery.deliverOrRetry(ImportTrace.forKey(key), decision);
                }
            } catch (RuntimeException e) {
                LOG.warning("2PC | Восстановление будет повторено | ключ=" + key + " | ошибка=" + e.getClass().getSimpleName());
            }
        }
    }
}
