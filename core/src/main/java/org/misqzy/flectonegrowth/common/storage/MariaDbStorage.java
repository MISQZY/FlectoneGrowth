package org.misqzy.flectonegrowth.common.storage;

import java.util.logging.Logger;

public final class MariaDbStorage extends AbstractSqlStorage {

    private static final String DEFAULT_PARAMS = "sslMode=disable&timezone=UTC";

    public MariaDbStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion) {
        super(logger, settings, pluginVersion);
    }

    public MariaDbStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion,
                          JdbcDriverProvider driverProvider) {
        super(logger, settings, pluginVersion, driverProvider);
    }

    @Override
    protected String buildJdbcUrl(SqlConnectionSettings settings) {
        return buildSanitizedJdbcUrl("jdbc:mariadb://", settings, DEFAULT_PARAMS);
    }

    @Override protected String storageName() { return "MariaDB"; }
    @Override public StorageType type() { return StorageType.MARIADB; }
}
