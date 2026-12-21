package itmo.is1.db;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@EnabledIfEnvironmentVariable(named = "IS1_TEST_JDBC_URL", matches = "jdbc:postgresql:.*")
class HikariPoolTest {
    @Test
    void enforcesCapacityAndReusesReturnedPostgresSession() throws SQLException {
        try (HikariDataSource pool = openTestPool()) {
            List<Connection> borrowed = new ArrayList<>();
            Set<Integer> backendPids = new HashSet<>();
            try {
                for (int i = 0; i < 12; i++) {
                    Connection connection = pool.getConnection();
                    borrowed.add(connection);
                    assertTrue(backendPids.add(backendPid(connection)));
                }
                assertEquals(12, pool.getHikariPoolMXBean().getActiveConnections());
                assertEquals(0, pool.getHikariPoolMXBean().getIdleConnections());
                long started = System.nanoTime();
                assertThrows(SQLTransientConnectionException.class, pool::getConnection);
                assertTrue(System.nanoTime() - started >= 4_900_000_000L,
                        "При занятом пуле запрос должен ждать настроенный таймаут в 5 секунд");

                Connection returned = borrowed.remove(borrowed.size() - 1);
                int returnedPid = backendPid(returned);
                returned.close();
                try (Connection reused = pool.getConnection()) {
                    assertEquals(returnedPid, backendPid(reused));
                }
            } finally {
                for (Connection connection : borrowed) {
                    connection.close();
                }
            }
        }
    }

    @Test
    void shutdownClosesThePool() throws SQLException {
        HikariDataSource pool = openTestPool();
        try (pool; Connection connection = pool.getConnection()) {
            assertTrue(connection.isValid(2));
        }
        assertTrue(pool.isClosed());
        assertThrows(SQLException.class, pool::getConnection);
    }

    private static HikariDataSource openTestPool() {
        return HikariPool.open(System.getenv("IS1_TEST_JDBC_URL"),
                System.getenv().getOrDefault("IS1_TEST_DB_USER", "postgres"),
                System.getenv().getOrDefault("IS1_TEST_DB_PASSWORD", ""));
    }

    private static int backendPid(Connection connection) throws SQLException {
        try (var statement = connection.createStatement();
             var result = statement.executeQuery("SELECT pg_backend_pid(), current_setting('application_name')")) {
            assertTrue(result.next());
            assertEquals("IS1-HikariCP", result.getString(2));
            return result.getInt(1);
        }
    }
}
