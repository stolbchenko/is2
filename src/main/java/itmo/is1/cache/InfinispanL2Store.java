package itmo.is1.cache;

import itmo.is1.cache.JpaCacheStatistics.Counts;
import org.eclipse.persistence.internal.identitymaps.CacheKey;
import org.eclipse.persistence.sessions.Session;
import org.infinispan.Cache;
import org.infinispan.configuration.cache.CacheMode;
import org.infinispan.configuration.cache.ConfigurationBuilder;
import org.infinispan.configuration.cache.StorageType;
import org.infinispan.configuration.global.GlobalConfigurationBuilder;
import org.infinispan.manager.DefaultCacheManager;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentMap;

final class InfinispanL2Store implements AutoCloseable {
    static final String SESSION_PROPERTY = InfinispanL2Store.class.getName();

    private DefaultCacheManager manager;
    private final Map<String, List<Cache<Object, CacheKey>>> regions = new LinkedHashMap<>();

    InfinispanL2Store() {
        for (Class<?> entity : InfinispanSessionCustomizer.ENTITIES) {
            regions.put(entity.getSimpleName(), new ArrayList<>());
        }
    }

    static InfinispanL2Store of(Session session) {
        return (InfinispanL2Store) session.getProperty(SESSION_PROPERTY);
    }

    synchronized ConcurrentMap<Object, CacheKey> openRegion(Class<?> entity) {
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
        String name = entity.getSimpleName();
        var maps = regions.get(name);
        Cache<Object, CacheKey> region = manager.createCache(name + "-" + (maps.size() + 1), config.build());
        maps.add(region);
        return region;
    }

    synchronized Map<String, Counts> countsByEntity() {
        Map<String, Counts> result = new LinkedHashMap<>();
        for (var entry : regions.entrySet()) {
            long hits = 0;
            long misses = 0;
            for (var region : entry.getValue()) {
                var stats = region.getAdvancedCache().getStats();
                hits += stats.getHits();
                misses += stats.getMisses();
            }
            result.put(entry.getKey(), new Counts(hits, misses));
        }
        return result;
    }

    @Override
    public synchronized void close() {
        if (manager != null) {
            manager.stop();
            manager = null;
            regions.values().forEach(List::clear);
        }
    }
}
