package org.misqzy.flectonegrowth.common.storage;

import java.sql.Driver;

/**
 * Resolves a {@link Driver} instance for a SQL {@link StorageType}.
 *
 * <p>Production platforms supply {@link LibbyDriverProvider}, which lazily
 * downloads the configured driver JAR via Libby and loads it in an
 * {@code IsolatedClassLoader}. Unit tests (and any environment where the driver
 * is already on the classpath) use {@link #CLASSPATH}.</p>
 */
@FunctionalInterface
public interface JdbcDriverProvider {

    /** Loads a JDBC {@link Driver} already present on the current classpath. */
    JdbcDriverProvider CLASSPATH = type -> {
        String className = driverClassName(type);
        return (Driver) Class.forName(className).getDeclaredConstructor().newInstance();
    };

    /** Returns an initialized JDBC {@link Driver} for {@code type}. */
    Driver load(StorageType type) throws Exception;

    /** Canonical JDBC driver entry-point class name for each SQL {@link StorageType}. */
    static String driverClassName(StorageType type) {
        return switch (type) {
            case H2 -> "org.h2.Driver";
            case MYSQL -> "com.mysql.cj.jdbc.Driver";
            case MARIADB -> "org.mariadb.jdbc.Driver";
            case YAML -> throw new IllegalArgumentException("YAML storage does not use a JDBC driver");
        };
    }
}
