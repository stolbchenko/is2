package itmo.is1.cache;

import org.eclipse.persistence.descriptors.ClassDescriptor;
import org.eclipse.persistence.internal.identitymaps.CacheIdentityMap;
import org.eclipse.persistence.internal.sessions.AbstractSession;

/** Supplies storage for EclipseLink's shared identity map while retaining its cache policy. */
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
}
