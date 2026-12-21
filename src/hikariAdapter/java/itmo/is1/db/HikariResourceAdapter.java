package itmo.is1.db;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.resource.spi.BootstrapContext;
import jakarta.resource.spi.ResourceAdapterInternalException;
import org.jboss.jca.adapters.jdbc.JDBCResourceAdapter;

import java.sql.Connection;
import java.sql.SQLException;

public final class HikariResourceAdapter extends JDBCResourceAdapter {
    private volatile HikariDataSource pool;

    @Override
    public void start(BootstrapContext context) throws ResourceAdapterInternalException {
        super.start(context);
        try {
            pool = HikariPool.open(jdbcUrl(), required("IS1_DB_USER"),
                    required("IS1_DB_PASSWORD"));
        } catch (RuntimeException e) {
            throw new ResourceAdapterInternalException("Не удалось запустить пул PostgreSQL", e);
        }
    }

    static String jdbcUrl() {
        return required("IS1_DB_JDBC_URL");
    }

    @Override
    public void stop() {
        HikariDataSource activePool = pool;
        pool = null;
        try {
            if (activePool != null) {
                activePool.close();
            }
        } finally {
            super.stop();
        }
    }

    Connection borrowConnection() throws SQLException {
        HikariDataSource activePool = pool;
        if (activePool == null) {
            throw new SQLException("Пул PostgreSQL не запущен");
        }
        try {
            return activePool.getConnection();
        } catch (SQLException e) {
            var stats = activePool.getHikariPoolMXBean();
            HikariPool.LOG.warning(() -> "Пул " + activePool.getPoolName() + " не выдал соединение. Занято="
                    + stats.getActiveConnections() + ", свободно=" + stats.getIdleConnections()
                    + ", всего=" + stats.getTotalConnections() + ", ожидают=" + stats.getThreadsAwaitingConnection());
            throw e;
        }
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("Укажите переменную окружения " + name);
        }
        return value;
    }
}
