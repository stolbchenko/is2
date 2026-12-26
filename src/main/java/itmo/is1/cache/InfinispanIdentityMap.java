package itmo.is1.cache;

import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.internal.identitymaps.CacheIdentityMap;
import org.eclipse.persistence.internal.identitymaps.CacheKey;
import org.eclipse.persistence.internal.identitymaps.LinkedCacheKey;
import org.eclipse.persistence.internal.sessions.AbstractSession;

public final class InfinispanIdentityMap extends CacheIdentityMap {
    private final boolean shared;

    public InfinispanIdentityMap(int size, ClassDescriptor descriptor, AbstractSession session, boolean isolated) {
        super(size, descriptor, session, isolated);
        shared = session.isServerSession() && !isolated;
        if (shared) {
            setCacheKeys(InfinispanL2Store.of(session).openRegion(descriptor.getJavaClass()));
        }
    }

    boolean isShared() {
        return shared;
    }

    @Override
    public CacheKey createCacheKey(Object id, Object object, Object writeLockValue, long readTime) {
        if (!shared) {
            return super.createCacheKey(id, object, writeLockValue, readTime);
        }
        return new InfinispanCacheKey(id, object, writeLockValue, readTime);
    }

    private static final class InfinispanCacheKey extends LinkedCacheKey {
        private InfinispanCacheKey(Object id, Object object, Object writeLockValue, long readTime) {
            super(id, object, writeLockValue, readTime, false);
        }

        @Override
        public boolean equals(CacheKey other) {
            return other != null && super.equals(other);
        }
    }
}
