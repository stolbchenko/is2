package itmo.is1.cache;

import itmo.is1.cache.JpaCacheStatistics.Counts;
import itmo.is1.entity.Person;
import org.eclipse.persistence.descriptors.RelationalDescriptor;
import org.eclipse.persistence.descriptors.invalidation.TimeToLiveCacheInvalidationPolicy;
import org.eclipse.persistence.sessions.server.ServerSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;

class L2CallStatisticsTest {
    private final ServerSession session = new ServerSession();
    private final InfinispanL2Store store = new InfinispanL2Store();
    private final RelationalDescriptor descriptor = new RelationalDescriptor();
    private final EclipseLinkCacheInterceptor interceptor;

    L2CallStatisticsTest() {
        session.setProperty(InfinispanL2Store.SESSION_PROPERTY, store);
        descriptor.setJavaClass(Person.class);
        descriptor.setCacheInvalidationPolicy(new TimeToLiveCacheInvalidationPolicy(600_000));
        var map = new InfinispanIdentityMap(10, descriptor, session, false);
        interceptor = new EclipseLinkCacheInterceptor(map, session);
        interceptor.put(1, new Person(), 1, System.currentTimeMillis());
    }

    @AfterEach
    void closeStore() {
        store.close();
    }

    @Test
    void countsOnlyLiveObjectsAndSkipsMergeAndIsolatedMaps() {
        interceptor.put(2, new Person(), 1, System.currentTimeMillis() - 700_000);
        interceptor.put(3, null, 1, System.currentTimeMillis());
        var isolated = new EclipseLinkCacheInterceptor(new InfinispanIdentityMap(10, descriptor, session, true), session);
        try (var call = L2CallStatistics.open()) {
            interceptor.getCacheKey(1, false);
            interceptor.getCacheKey(2, false);
            interceptor.getCacheKey(3, false);
            interceptor.getCacheKey(4, false);
            interceptor.getCacheKey(1, true);
            isolated.getCacheKey(4, false);
            assertEquals(new Counts(1, 3), call.counts("Person"));
        }
    }

    @Test
    void simultaneousLookupsUseSeparateCounters() throws Exception {
        var barrier = new CyclicBarrier(2);
        var workers = Executors.newFixedThreadPool(2);
        try {
            var warm = workers.submit(() -> lookup(1, barrier));
            var cold = workers.submit(() -> lookup(2, barrier));
            assertEquals(new Counts(1, 0), warm.get(10, TimeUnit.SECONDS));
            assertEquals(new Counts(0, 1), cold.get(10, TimeUnit.SECONDS));
        } finally {
            workers.shutdownNow();
        }
    }

    private Counts lookup(int id, CyclicBarrier barrier) throws Exception {
        try (var call = L2CallStatistics.open()) {
            barrier.await(5, TimeUnit.SECONDS);
            interceptor.getCacheKey(id, false);
            barrier.await(5, TimeUnit.SECONDS);
            return call.counts("Person");
        }
    }

    @Test
    void nestedCallsAndReusedThreadsDoNotLeakStatistics() {
        try (var outer = L2CallStatistics.open()) {
            interceptor.getCacheKey(1, false);
            try (var inner = L2CallStatistics.open()) {
                interceptor.getCacheKey(2, false);
                assertEquals(new Counts(0, 1), inner.counts("Person"));
            }
            interceptor.getCacheKey(1, false);
            assertEquals(new Counts(2, 0), outer.counts("Person"));
        }
        interceptor.getCacheKey(2, false);
        try (var next = L2CallStatistics.open()) {
            assertEquals(new Counts(0, 0), next.counts("Person"));
        }
    }
}
