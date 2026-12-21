package itmo.is1.cache;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.persistence.EntityManagerFactory;
import jakarta.persistence.PersistenceUnit;
import org.eclipse.persistence.jpa.JpaEntityManagerFactory;
import org.eclipse.persistence.sessions.server.ServerSession;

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
        InfinispanL2Store.Counts counts = InfinispanL2Store.of(session).counts();
        return new Snapshot(loggingEnabled, counts.hits(), counts.misses());
    }

    public record Snapshot(boolean loggingEnabled, long hits, long misses) {
    }
}
