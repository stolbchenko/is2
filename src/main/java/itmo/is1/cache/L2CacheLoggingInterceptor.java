package itmo.is1.cache;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;

import java.util.logging.Level;
import java.util.logging.Logger;

@LogL2Cache
@Interceptor
@Priority(Interceptor.Priority.APPLICATION)
public class L2CacheLoggingInterceptor {
    private static final Logger LOG = Logger.getLogger(L2CacheLoggingInterceptor.class.getName());

    @Inject
    JpaCacheStatistics statistics;

    @AroundInvoke
    public Object observe(InvocationContext context) throws Exception {
        if (!statistics.isLoggingEnabled()) {
            return context.proceed();
        }
        JpaCacheStatistics.Snapshot before = snapshotForLog();
        try {
            return context.proceed();
        } finally {
            if (before != null && statistics.isLoggingEnabled()) {
                JpaCacheStatistics.Snapshot after = snapshotForLog();
                if (after != null) {
                    var method = context.getMethod();
                    LOG.info(() -> ("JPA L2 cache | Infinispan/Person | %s.%s"
                            + " | за интервал hits=%+d, misses=%+d | всего hits=%d, misses=%d").formatted(
                            method.getDeclaringClass().getSimpleName(), method.getName(),
                            after.hits() - before.hits(), after.misses() - before.misses(),
                            after.hits(), after.misses()));
                }
            }
        }
    }

    private JpaCacheStatistics.Snapshot snapshotForLog() {
        try {
            return statistics.snapshot();
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Не удалось получить статистику L2 Infinispan для Person", e);
            return null;
        }
    }
}
