package itmo.is1.cache;

import org.eclipse.persistence.internal.identitymaps.CacheKey;
import org.eclipse.persistence.sessions.Session;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.cache.StorageType;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;

import java.util.concurrent.ConcurrentMap;

final class InfinispanL2Store implements AutoCloseable {
    static final String SESSION_PROPERTY = InfinispanL2Store.class.getName();

    private DefaultCacheManager manager;
    private int nextRegion;

    static InfinispanL2Store of(Session session) {
        return (InfinispanL2Store) session.getProperty(SESSION_PROPERTY);
    }

    synchronized ConcurrentMap<Object, CacheKey> openRegion() {
        if (manager == null) {
            manager = new DefaultCacheManager(new GlobalConfigurationBuilder().nonClusteredDefault()
                    .classLoader(InfinispanL2Store.class.getClassLoader()).build());
        }
        ConfigurationBuilder config = new ConfigurationBuilder();
        config.clustering().cacheMode(CacheMode.LOCAL);
        config.encoding().mediaType("application/x-java-object");
        config.statistics().enable();
        // EclipseLink owns eviction and expiry. Infinispan must keep live CacheKey locks reachable.
        config.memory().storage(StorageType.HEAP).maxCount(-1);
        config.expiration().lifespan(-1).maxIdle(-1);
        return manager.createCache("person-" + ++nextRegion, config.build());
    }

    synchronized Counts counts() {
        long hits = 0;
        long misses = 0;
        if (manager != null) {
            for (String name : manager.getCacheNames()) {
                Cache<?, ?> region = manager.getCache(name, false);
                if (region != null) {
                    hits += region.getAdvancedCache().getStats().getHits();
                    misses += region.getAdvancedCache().getStats().getMisses();
                }
            }
        }
        return new Counts(hits, misses);
    }

    @Override
    public synchronized void close() {
        if (manager != null) {
            manager.stop();
            manager = null;
        }
    }

    record Counts(long hits, long misses) {
    }
}
