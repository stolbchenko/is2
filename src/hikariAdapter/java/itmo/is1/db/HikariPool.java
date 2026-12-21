package itmo.is1.db;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.util.logging.Logger;

final class HikariPool {
    static final String DRIVER_CLASS = "org.postgresql.Driver";
    static final Logger LOG = Logger.getLogger("itmo.is1.db.HikariPool");

    private HikariPool() {
    }

    static HikariDataSource open(String jdbcUrl, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setPoolName("IS1-PostgreSQL");
        config.setJdbcUrl(jdbcUrl);
        config.setDriverClassName(DRIVER_CLASS);
        config.setUsername(user);
        config.setPassword(password);
        config.setMaximumPoolSize(12);
        config.setMinimumIdle(2);
        config.setConnectionTimeout(5_000);
        config.setValidationTimeout(2_000);
        config.setIdleTimeout(300_000);
        config.setMaxLifetime(1_500_000);
        config.setInitializationFailTimeout(5_000);
        config.addDataSourceProperty("tcpKeepAlive", true);
        config.addDataSourceProperty("ApplicationName", "IS1-HikariCP");
        HikariDataSource pool = new HikariDataSource(config);
        LOG.info(() -> "Пул " + pool.getPoolName() + " готов. Лимит соединений=" + pool.getMaximumPoolSize()
                + ", минимум свободных=" + pool.getMinimumIdle()
                + ", ожидание соединения=" + pool.getConnectionTimeout() + " мс"
                + ", проверка=" + pool.getValidationTimeout() + " мс"
                + ", простой=" + pool.getIdleTimeout() + " мс"
                + ", срок службы=" + pool.getMaxLifetime() + " мс"
                + ", ожидание при запуске=" + pool.getInitializationFailTimeout() + " мс");
        return pool;
    }
}
