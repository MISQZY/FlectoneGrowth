package org.misqzy.flectonegrowth.common.storage;

import java.util.logging.Logger;

public final class MariaDbStorage extends AbstractSqlStorage {

    private static final String DEFAULT_PARAMS = "sslMode=disable&timezone=UTC";

    public MariaDbStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion) {
        super(logger, settings, pluginVersion);
    }

    @Override
    protected String buildJdbcUrl(SqlConnectionSettings settings) {
        return buildSanitizedJdbcUrl("jdbc:mariadb://", settings, DEFAULT_PARAMS);
    }

    @Override protected String driverClassName() { return "org.mariadb.jdbc.Driver"; }
    @Override protected String storageName() { return "MariaDB"; }
    @Override public StorageType type() { return StorageType.MARIADB; }
}
