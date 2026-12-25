package itmo.is1.db;

import jakarta.resource.ResourceException;
import jakarta.resource.spi.ConnectionManager;
import jakarta.resource.spi.ConnectionRequestInfo;
import jakarta.resource.spi.ManagedConnection;
import org.jboss.jca.adapters.jdbc.extensions.novendor.JDBC4ValidConnectionChecker;
import org.jboss.jca.adapters.jdbc.local.LocalManagedConnection;
import org.jboss.jca.adapters.jdbc.local.LocalManagedConnectionFactory;

import javax.security.auth.Subject;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.Properties;

public final class HikariManagedConnectionFactory extends LocalManagedConnectionFactory {
    private static final long serialVersionUID = 1L;

    @Override
    public Object createConnectionFactory(ConnectionManager manager) throws ResourceException {
        // IronJacamar checks the driver metadata before publishing its managed DataSource.
        setDriverClass(HikariPool.DRIVER_CLASS);
        setConnectionURL(HikariResourceAdapter.jdbcUrl());
        // IronJacamar может повторно выдать обёртку без нового обращения к HikariCP.
        setValidConnectionCheckerClassName(JDBC4ValidConnectionChecker.class.getName());
        getValidConnectionCheckerProps().setProperty("pingTimeOut", "2");
        return super.createConnectionFactory(manager);
    }

    @Override
    public ManagedConnection createManagedConnection(Subject subject, ConnectionRequestInfo request)
            throws ResourceException {
        Properties credentials = getConnectionProperties(connectionProps, subject, request);
        if (!credentials.isEmpty()) {
            throw new ResourceException("Учётная запись PostgreSQL задаётся один раз для всего пула");
        }
        HikariResourceAdapter adapter = (HikariResourceAdapter) getResourceAdapter();
        try {
            Connection connection = adapter.borrowConnection();
            try {
                return new LocalManagedConnection(this, connection, credentials,
                        transactionIsolation, getPreparedStatementCacheSize());
            } catch (SQLException | RuntimeException e) {
                try {
                    connection.close();
                } catch (SQLException closeError) {
                    e.addSuppressed(closeError);
                }
                throw e;
            }
        } catch (SQLException e) {
            throw new ResourceException("Не удалось получить соединение из HikariCP", e);
        }
    }
}
