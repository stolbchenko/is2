package itmo.is1.cache;

import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Location;
import itmo.is1.entity.Person;
import org.eclipse.persistence.config.CacheIsolationType;
import org.eclipse.persistence.config.SessionCustomizer;
import org.eclipse.persistence.descriptors.invalidation.TimeToLiveCacheInvalidationPolicy;
import org.eclipse.persistence.sessions.Session;
import org.eclipse.persistence.sessions.SessionEvent;
import org.eclipse.persistence.sessions.SessionEventAdapter;

import java.util.List;

public final class InfinispanSessionCustomizer implements SessionCustomizer {
    static final List<Class<?>> ENTITIES = List.of(Person.class, Coordinates.class, Location.class);
    static final int CAPACITY = 1_000;
    static final long EXPIRY_MILLIS = 600_000;

    @Override
    public void customize(Session session) {
        for (Class<?> entity : ENTITIES) {
            var descriptor = session.getDescriptor(entity);
            descriptor.setCacheIsolation(CacheIsolationType.PROTECTED);
            descriptor.setIdentityMapClass(InfinispanIdentityMap.class);
            descriptor.setCacheInterceptorClass(EclipseLinkCacheInterceptor.class);
            descriptor.setIdentityMapSize(CAPACITY);
            descriptor.setCacheInvalidationPolicy(new TimeToLiveCacheInvalidationPolicy(EXPIRY_MILLIS));
        }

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
