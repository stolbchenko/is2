package itmo.is1.cache;

import itmo.is1.entity.Person;
import org.eclipse.persistence.config.CacheIsolationType;
import org.eclipse.persistence.config.SessionCustomizer;
import org.eclipse.persistence.descriptors.invalidation.TimeToLiveCacheInvalidationPolicy;
import org.eclipse.persistence.sessions.Session;
import org.eclipse.persistence.sessions.SessionEvent;
import org.eclipse.persistence.sessions.SessionEventAdapter;

public final class InfinispanSessionCustomizer implements SessionCustomizer {
    static final int CAPACITY = 1_000;
    static final long EXPIRY_MILLIS = 600_000;

    @Override
    public void customize(Session session) {
        var descriptor = session.getDescriptor(Person.class);
        descriptor.setCacheIsolation(CacheIsolationType.PROTECTED);
        descriptor.setIdentityMapClass(InfinispanIdentityMap.class);
        descriptor.setIdentityMapSize(CAPACITY);
        descriptor.setCacheInvalidationPolicy(new TimeToLiveCacheInvalidationPolicy(EXPIRY_MILLIS));

        InfinispanL2Store store = new InfinispanL2Store();
        session.setProperty(InfinispanL2Store.SESSION_PROPERTY, store);
        session.getEventManager().addListener(new SessionEventAdapter() {
            @Override
            public void postLogout(SessionEvent event) {
                store.close();
            }
        });
    }
}
