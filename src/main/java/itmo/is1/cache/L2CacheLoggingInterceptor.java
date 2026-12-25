package itmo.is1.cache;

import jakarta.annotation.Priority;
import jakarta.inject.Inject;
import jakarta.interceptor.AroundInvoke;
import jakarta.interceptor.Interceptor;
import jakarta.interceptor.InvocationContext;
import jakarta.ws.rs.PathParam;

import java.util.UUID;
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
        L2CallStatistics call = L2CallStatistics.open();
        try (call) {
            return context.proceed();
        } finally {
            if (statistics.isLoggingEnabled()) {
                logCall(context, call);
            }
        }
    }

    private void logCall(InvocationContext context, L2CallStatistics call) {
        try {
            var method = context.getMethod();
            String operation = method.getDeclaringClass().getSimpleName() + "." + method.getName();
            String callId = UUID.randomUUID().toString();
            String personId = personId(context);
            statistics.snapshot().entities().forEach((entity, total) -> {
                var local = call.counts(entity);
                LOG.info(() -> ("JPA L2 cache | %s | %s | callId=%s%s"
                        + " | EclipseLink за вызов hits=%d, misses=%d"
                        + " | Infinispan всего hits=%d, misses=%d").formatted(
                        entity, operation, callId, personId, local.hits(), local.misses(),
                        total.hits(), total.misses()));
            });
        } catch (RuntimeException e) {
            LOG.log(Level.WARNING, "Не удалось записать статистику L2", e);
        }
    }

    private String personId(InvocationContext context) {
        var parameters = context.getMethod().getParameters();
        for (int i = 0; i < parameters.length; i++) {
            PathParam path = parameters[i].getAnnotation(PathParam.class);
            if (path != null && path.value().equals("id")) {
                return " | personId=" + context.getParameters()[i];
            }
        }
        return "";
    }
}
