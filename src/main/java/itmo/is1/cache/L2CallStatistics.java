package itmo.is1.cache;

import itmo.is1.cache.JpaCacheStatistics.Counts;
import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.internal.identitymaps.CacheKey;

import java.util.HashMap;
import java.util.Map;

final class L2CallStatistics implements AutoCloseable {
    private static final ThreadLocal<L2CallStatistics> CURRENT = new ThreadLocal<>();
    private static final Counts EMPTY = new Counts(0, 0);

    private final Map<String, Counts> counts = new HashMap<>();
    private final L2CallStatistics parent;

    private L2CallStatistics(L2CallStatistics parent) {
        this.parent = parent;
    }

    static L2CallStatistics open() {
        var call = new L2CallStatistics(CURRENT.get());
        CURRENT.set(call);
        return call;
    }

    static void record(ClassDescriptor descriptor, CacheKey key) {
        L2CallStatistics call = CURRENT.get();
        if (call == null) {
            return;
        }
        boolean hit = key != null && key.getObject() != null
                && !descriptor.getCacheInvalidationPolicy().isInvalidated(key);
        String entity = descriptor.getJavaClass().getSimpleName();
        Counts previous = call.counts(entity);
        call.counts.put(entity, hit
                ? new Counts(previous.hits() + 1, previous.misses())
                : new Counts(previous.hits(), previous.misses() + 1));
    }

    Counts counts(String entity) {
        return counts.getOrDefault(entity, EMPTY);
    }

    @Override
    public void close() {
        if (parent == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(parent);
        }
    }
}
