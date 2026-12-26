package itmo.is1.cache;

import itmo.is1.entity.Coordinates;
import itmo.is1.entity.Location;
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
    void competingInsertKeepsTheExistingCacheKey() {
        ServerSession session = new ServerSession();
        var descriptor = new RelationalDescriptor();
        descriptor.setJavaClass(Person.class);
        try (InfinispanL2Store store = new InfinispanL2Store()) {
            session.setProperty(InfinispanL2Store.SESSION_PROPERTY, store);
            var map = new InfinispanIdentityMap(2, descriptor, session, false);
            var first = map.createCacheKey(1, new Person(), 1, 0);
            var second = map.createCacheKey(1, new Person(), 1, 0);
            assertNull(map.getCacheKeys().putIfAbsent(1, first));
            assertSame(first, map.getCacheKeys().putIfAbsent(1, second));
            assertSame(first, map.getCacheKeys().get(1));
        }
    }

    @Test
    void separatesIdenticalIdsAndCountsByEntity() {
        ServerSession session = new ServerSession();
        try (InfinispanL2Store store = new InfinispanL2Store()) {
            session.setProperty(InfinispanL2Store.SESSION_PROPERTY, store);
            for (Class<?> entity : InfinispanSessionCustomizer.ENTITIES) {
                var descriptor = new RelationalDescriptor();
                descriptor.setJavaClass(entity);
                var map = new InfinispanIdentityMap(2, descriptor, session, false);
                assertNull(map.getCacheKey(1, false));
                var key = map.put(1, new Object(), 1, 0);
                assertSame(key, map.getCacheKey(1, false));
                if (entity == Coordinates.class) {
                    assertSame(key, map.getCacheKey(1, false));
                }
            }
            var counts = store.countsByEntity();
            assertEquals(1, counts.get(Person.class.getSimpleName()).hits());
            assertEquals(2, counts.get(Coordinates.class.getSimpleName()).hits());
            assertEquals(1, counts.get(Location.class.getSimpleName()).hits());
            counts.values().forEach(value -> assertEquals(1, value.misses()));
        }
    }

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
            var counts = store.countsByEntity().get("Person");
            assertTrue(counts.hits() >= 2);
            assertTrue(counts.misses() >= 1);
        }
    }
}
