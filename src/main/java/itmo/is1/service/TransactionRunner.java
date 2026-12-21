package itmo.is1.service;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import jakarta.transaction.Status;
import jakarta.transaction.SystemException;
import jakarta.transaction.UserTransaction;

import java.sql.SQLException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Supplier;
import java.util.logging.Logger;


@ApplicationScoped
public class TransactionRunner {


    static final int MAX_ATTEMPTS = 20;
    static final long MAX_PAUSE_MILLIS = 500;

    private static final Set<String> RETRYABLE_SQL_STATES = Set.of("40001", "40P01");

    private static final String OPTIMISTIC_LOCK = "OptimisticLockException";

    private static final Logger LOG = Logger.getLogger(TransactionRunner.class.getName());

    @Inject
    UserTransaction transaction;

    @PersistenceContext(unitName = "is1PU")
    EntityManager em;

    public <T> T serializable(Supplier<T> work) {
        return runWithRetries(work, this::useSerializableIsolation);
    }

    public <T> T readCommitted(Supplier<T> work) {
        return runWithRetries(work, this::useReadCommittedIsolation);
    }

    private <T> T runWithRetries(Supplier<T> work, Runnable configureIsolation) {
        for (int attempt = 1; ; attempt++) {
            try {
                return runOnce(work, configureIsolation);
            } catch (RuntimeException e) {
                if (!isRetryable(e)) {
                    throw e;
                }
                if (attempt >= MAX_ATTEMPTS) {
                    LOG.warning("Операция не выполнена за " + MAX_ATTEMPTS
                            + " попыток из-за конфликтов параллельных транзакций");
                    throw ApiException.concurrencyFailure(
                            "Операция конфликтует с одновременными изменениями других пользователей, "
                                    + "повторите попытку");
                }
                int next = attempt + 1;
                LOG.fine(() -> "Конфликт транзакций, повтор операции, попытка " + next);
                pause(attempt);
            }
        }
    }

    public void serializable(Runnable work) {
        serializable(() -> {
            work.run();
            return null;
        });
    }

    public void readCommitted(Runnable work) {
        readCommitted(() -> {
            work.run();
            return null;
        });
    }

    private <T> T runOnce(Supplier<T> work, Runnable configureIsolation) {
        begin();
        boolean committed = false;
        try {
            configureIsolation.run();
            T result = work.get();
            commit();
            committed = true;
            return result;
        } finally {
            if (!committed) {
                rollbackQuietly();
            }
        }
    }

    void useSerializableIsolation() {
        em.createNativeQuery("SET TRANSACTION ISOLATION LEVEL SERIALIZABLE").executeUpdate();
    }

    void useReadCommittedIsolation() {
        em.createNativeQuery("SET TRANSACTION ISOLATION LEVEL READ COMMITTED").executeUpdate();
    }

    void pause(int attempt) {
        long millis = ThreadLocalRandom.current().nextLong(1, backoffCeiling(attempt) + 1);
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Повтор операции прерван", e);
        }
    }

    static long backoffCeiling(int attempt) {
        return Math.min(MAX_PAUSE_MILLIS, 10L << Math.min(attempt - 1, 10));
    }


    static boolean isRetryable(Throwable error) {
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> pending = new ArrayDeque<>();
        pending.push(error);
        while (!pending.isEmpty()) {
            Throwable t = pending.pop();
            if (!visited.add(t)) {
                continue;
            }
            if (OPTIMISTIC_LOCK.equals(t.getClass().getSimpleName())) {
                return true;
            }
            if (t instanceof SQLException sql) {
                for (SQLException e = sql; e != null; e = e.getNextException()) {
                    String sqlState = e.getSQLState();
                    if (sqlState != null && RETRYABLE_SQL_STATES.contains(sqlState)) {
                        return true;
                    }
                }
            }
            if (t.getCause() != null) {
                pending.push(t.getCause());
            }
            for (Throwable suppressed : t.getSuppressed()) {
                pending.push(suppressed);
            }
        }
        return false;
    }

    private void begin() {
        try {
            transaction.begin();
        } catch (Exception e) {
            throw new IllegalStateException("Не удалось начать транзакцию", e);
        }
    }

    private void commit() {
        try {
            transaction.commit();
        } catch (RuntimeException e) {
            throw e;
        } catch (Exception e) {
            // RollbackException и т. п.: причина (в т. ч. ошибка сериализации) — в цепочке cause
            throw new TransactionFailedException(e);
        }
    }

    private void rollbackQuietly() {
        try {
            if (transaction.getStatus() != Status.STATUS_NO_TRANSACTION) {
                transaction.rollback();
            }
        } catch (SystemException | RuntimeException e) {
            LOG.warning("Не удалось откатить транзакцию: " + e);
        }
    }

    static class TransactionFailedException extends RuntimeException {
        TransactionFailedException(Throwable cause) {
            super("Транзакция не зафиксирована: " + cause.getMessage(), cause);
        }
    }
}
