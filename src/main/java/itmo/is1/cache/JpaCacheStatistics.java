package itmo.is1.cache;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceUnit;
import org.eclipse.persistence.jpa.JpaEntityManagerFactory;
import org.eclipse.persistence.sessions.server.ServerSession;

import java.util.Map;

@ApplicationScoped
public class JpaCacheStatistics {
    @PersistenceUnit(unitName = "is1PU")
    EntityManagerFactory entityManagerFactory;

    private volatile boolean loggingEnabled;

    public boolean isLoggingEnabled() {
        return loggingEnabled;
    }

    public void setLoggingEnabled(boolean enabled) {
        loggingEnabled = enabled;
    }

    public Snapshot snapshot() {
        ServerSession session = entityManagerFactory.unwrap(JpaEntityManagerFactory.class).getServerSession();
        Map<String, Counts> entities = InfinispanL2Store.of(session).countsByEntity();
        long hits = entities.values().stream().mapToLong(Counts::hits).sum();
        long misses = entities.values().stream().mapToLong(Counts::misses).sum();
        return new Snapshot(loggingEnabled, hits, misses, entities);
    }

    public record Counts(long hits, long misses) {
    }

    public record Snapshot(boolean loggingEnabled, long hits, long misses, Map<String, Counts> entities) {
    }
}
