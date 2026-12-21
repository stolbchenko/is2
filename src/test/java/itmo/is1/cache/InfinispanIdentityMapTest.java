package itmo.is1.cache;

import itmo.is1.entity.Person;
import org.eclipse.persistence.descriptors.RelationalDescriptor;
import org.eclipse.persistence.sessions.server.ServerSession;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class InfinispanIdentityMapTest {
    @Test
    void storesTheSharedCacheKeysInInfinispanAndEvictsThroughEclipseLink() {
        ServerSession session = new ServerSession();
        var descriptor = new RelationalDescriptor();
        descriptor.setJavaClass(Person.class);

        try (InfinispanL2Store store = new InfinispanL2Store()) {
            session.setProperty(InfinispanL2Store.SESSION_PROPERTY, store);
            InfinispanIdentityMap map = new InfinispanIdentityMap(2, descriptor, session, false);
            var first = map.put(1, new Person(), 1, 0);
            map.put(2, new Person(), 1, 0);
            assertSame(first, map.getCacheKey(1, false));

            map.put(3, new Person(), 1, 0);
            assertEquals(2, map.getSize());
            assertSame(first, map.getCacheKey(1, false));
            assertNull(map.getCacheKey(2, false));
            assertTrue(store.counts().hits() >= 2);
            assertTrue(store.counts().misses() >= 1);
        }
    }
}
