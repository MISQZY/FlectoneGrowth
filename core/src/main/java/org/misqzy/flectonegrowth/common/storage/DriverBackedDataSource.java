package org.misqzy.flectonegrowth.common.storage;

import javax.sql.DataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Objects;
import java.util.Properties;
import java.util.logging.Logger;

/**
 * Minimal {@link DataSource} backed directly by a {@link Driver} instance.
 *
 * <p>Bypasses {@link DriverManager}, which refuses to expose JDBC drivers
 * loaded from a child or isolated {@link ClassLoader}. Handing this directly to
 * {@code HikariConfig#setDataSource} lets HikariCP pool connections from a
 * Libby-isolated driver with zero classpath pollution or bytecode relocation.</p>
 */
public final class DriverBackedDataSource implements DataSource {

    private final Driver driver;
    private final String jdbcUrl;
    private final Properties baseProperties;
    private volatile int loginTimeout;

    public DriverBackedDataSource(Driver driver, String jdbcUrl, Properties properties) {
        this.driver = Objects.requireNonNull(driver, "driver");
        this.jdbcUrl = Objects.requireNonNull(jdbcUrl, "jdbcUrl");
        this.baseProperties = copyProperties(properties);
    }

    @Override
    public Connection getConnection() throws SQLException {
        return connect(copyProperties(baseProperties));
    }

    @Override
    public Connection getConnection(String username, String password) throws SQLException {
        Properties props = copyProperties(baseProperties);
        if (username != null) props.setProperty("user", username);
        if (password != null) props.setProperty("password", password);
        return connect(props);
    }

    private Connection connect(Properties props) throws SQLException {
        Connection connection = driver.connect(jdbcUrl, props);
        if (connection == null) {
            throw new SQLException("JDBC driver " + driver.getClass().getName() + " declined URL");
        }
        return connection;
    }

    private static Properties copyProperties(Properties source) {
        Properties copy = new Properties();
        if (source != null) {
            copy.putAll(source);
        }
        return copy;
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        // HikariCP does not use DataSource#setLogWriter
    }

    @Override
    public void setLoginTimeout(int seconds) {
        this.loginTimeout = Math.max(0, seconds);
    }

    @Override
    public int getLoginTimeout() {
        return this.loginTimeout;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public <T> T unwrap(Class<T> iface) throws SQLException {
        if (iface != null && iface.isInstance(this)) {
            return iface.cast(this);
        }
        throw new SQLException("Not a wrapper for " + iface);
    }

    @Override
    public boolean isWrapperFor(Class<?> iface) {
        return iface != null && iface.isInstance(this);
    }
}
