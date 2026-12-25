package itmo.is1.cache;

import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.internal.identitymaps.CacheKey;
import org.eclipse.persistence.internal.identitymaps.IdentityMap;
import org.eclipse.persistence.internal.sessions.AbstractSession;
import org.eclipse.persistence.sessions.interceptors.CacheInterceptor;
import org.eclipse.persistence.sessions.interceptors.CacheKeyInterceptor;

import java.util.Map;

public final class EclipseLinkCacheInterceptor extends CacheInterceptor {
    public EclipseLinkCacheInterceptor(IdentityMap map, AbstractSession session) {
        super(map, session);
    }

    @Override
    public CacheKey getCacheKey(Object primaryKey, boolean forMerge) {
        CacheKey key = super.getCacheKey(primaryKey, forMerge);
        if (!forMerge && targetIdentityMap instanceof InfinispanIdentityMap map && map.isShared()) {
            L2CallStatistics.record(getDescriptor(), key);
        }
        return key;
    }

    @Override
    protected CacheKeyInterceptor createCacheKeyInterceptor(CacheKey key) {
        return key == null ? null : new CacheKeyInterceptor(key);
    }

    @Override
    public Object clone() {
        return new EclipseLinkCacheInterceptor((IdentityMap) targetIdentityMap.clone(), interceptedSession);
    }

    @Override
    public void release() {
        targetIdentityMap.release();
    }

    @Override
    public Map<Object, Object> getAllFromIdentityMapWithEntityPK(
            Object[] keys, ClassDescriptor descriptor, AbstractSession session) {
        return targetIdentityMap.getAllFromIdentityMapWithEntityPK(keys, descriptor, session);
    }

    @Override
    public Map<Object, CacheKey> getAllCacheKeysFromIdentityMapWithEntityPK(
            Object[] keys, ClassDescriptor descriptor, AbstractSession session) {
        return targetIdentityMap.getAllCacheKeysFromIdentityMapWithEntityPK(keys, descriptor, session);
    }
}
