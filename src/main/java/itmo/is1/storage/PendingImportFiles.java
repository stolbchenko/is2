package itmo.is1.storage;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Transactional;

import java.util.List;
import java.util.UUID;

import static jakarta.transaction.Transactional.TxType.MANDATORY;
import static jakarta.transaction.Transactional.TxType.REQUIRES_NEW;

/** Durable coordinator journal. Decisions are immutable once committed. */
@ApplicationScoped
public class PendingImportFiles {
    public enum Decision { PREPARING, COMMIT, ABORT, ABSENT }

    private static final int RECOVERY_GRACE_SECONDS = recoveryGraceSeconds();

    private static int recoveryGraceSeconds() {
        String demo = System.getenv("IS1_IMPORT_DEMO_DIR");
        String seconds = System.getenv("IS1_IMPORT_DEMO_RECOVERY_SECONDS");
        if (demo == null || demo.isBlank() || seconds == null || seconds.isBlank()) {
            return 300;
        }
        int value = Integer.parseInt(seconds);
        if (value < 20 || value > 300) {
            throw new IllegalArgumentException("IS1_IMPORT_DEMO_RECOVERY_SECONDS должен быть от 20 до 300");
        }
        return value;
    }

    @PersistenceContext(unitName = "is1PU")
    EntityManager em;

    @Transactional(REQUIRES_NEW)
    public String reserve() {
        String key = "imports/" + UUID.randomUUID();
        em.createNativeQuery("INSERT INTO pending_import_file (storage_key) VALUES (?1)")
                .setParameter(1, key).executeUpdate();
        return key;
    }

    @Transactional(MANDATORY)
    public void beginPrepare(String key) {
        // Keep a row lock throughout the database participant's SERIALIZABLE transaction.
        int updated = em.createNativeQuery("""
                UPDATE pending_import_file SET decision = 'PREPARING'
                WHERE storage_key = ?1 AND decision = 'PREPARING'
                """).setParameter(1, key).executeUpdate();
        if (updated != 1) {
            throw new IllegalStateException("Подготовка импорта уже завершена");
        }
    }

    @Transactional(MANDATORY)
    public void decideCommit(String key) {
        // Evaluate deferred constraints while the participant is still in PREPARE.
        em.createNativeQuery("SET CONSTRAINTS ALL IMMEDIATE").executeUpdate();
        // The global COMMIT decision and the domain data become durable in the same commit.
        int updated = em.createNativeQuery("""
                UPDATE pending_import_file SET decision = 'COMMIT', ready_at = CURRENT_TIMESTAMP
                WHERE storage_key = ?1 AND decision = 'PREPARING'
                """).setParameter(1, key).executeUpdate();
        if (updated != 1) {
            throw new IllegalStateException("Не удалось зафиксировать решение COMMIT");
        }
    }

    @Transactional(REQUIRES_NEW)
    public Decision decideAbort(String key, boolean uncertainUpload) {
        // Wait for the database participant if its commit result is unknown.
        // If it committed, the WHERE condition cannot match COMMIT.
        em.createNativeQuery("""
                UPDATE pending_import_file
                SET decision = 'ABORT', ready_at = CURRENT_TIMESTAMP
                    + CASE WHEN ?2 = 1 THEN ?3 * INTERVAL '1 second' ELSE INTERVAL '0 seconds' END
                WHERE storage_key = ?1 AND decision = 'PREPARING'
                """).setParameter(1, key).setParameter(2, uncertainUpload ? 1 : 0)
                .setParameter(3, RECOVERY_GRACE_SECONDS).executeUpdate();
        return decision(key);
    }

    @Transactional(REQUIRES_NEW)
    public Decision decideExpired(String key) {
        em.createNativeQuery("""
                UPDATE pending_import_file SET decision = 'ABORT', ready_at = CURRENT_TIMESTAMP
                WHERE storage_key = ?1 AND decision = 'PREPARING'
                    AND created_at < CURRENT_TIMESTAMP - ?2 * INTERVAL '1 second'
                """).setParameter(1, key).setParameter(2, RECOVERY_GRACE_SECONDS).executeUpdate();
        List<?> rows = em.createNativeQuery("""
                SELECT decision FROM pending_import_file
                WHERE storage_key = ?1 AND decision IN ('COMMIT', 'ABORT') AND ready_at <= CURRENT_TIMESTAMP
                """).setParameter(1, key).getResultList();
        return rows.isEmpty() ? Decision.ABSENT : Decision.valueOf(rows.get(0).toString());
    }

    private Decision decision(String key) {
        List<?> rows = em.createNativeQuery("SELECT decision FROM pending_import_file WHERE storage_key = ?1")
                .setParameter(1, key).getResultList();
        return rows.isEmpty() ? Decision.ABSENT : Decision.valueOf(rows.get(0).toString());
    }

    @Transactional(REQUIRES_NEW)
    public void acknowledge(String key, Decision decision) {
        em.createNativeQuery("DELETE FROM pending_import_file WHERE storage_key = ?1 AND decision = ?2")
                .setParameter(1, key).setParameter(2, decision.name()).executeUpdate();
    }

    // Каждый проход таймера получает соединение в новой JTA-транзакции после обрыва связи.
    @Transactional(REQUIRES_NEW)
    @SuppressWarnings("unchecked")
    public List<String> recoverable() {
        return em.createNativeQuery("""
                SELECT storage_key FROM pending_import_file
                WHERE (decision = 'PREPARING' AND created_at < CURRENT_TIMESTAMP - ?1 * INTERVAL '1 second')
                   OR (decision IN ('COMMIT', 'ABORT') AND ready_at <= CURRENT_TIMESTAMP)
                ORDER BY created_at
                """).setParameter(1, RECOVERY_GRACE_SECONDS).getResultList();
    }
}
