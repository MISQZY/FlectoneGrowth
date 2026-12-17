package org.misqzy.flectonegrowth.common.storage;

import java.util.logging.Logger;

public final class MySQLStorage extends AbstractSqlStorage {

    private static final String DEFAULT_PARAMS = "useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC";

    public MySQLStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion) {
        super(logger, settings, pluginVersion);
    }

    @Override
    protected String buildJdbcUrl(SqlConnectionSettings settings) {
        return buildSanitizedJdbcUrl("jdbc:mysql://", settings, DEFAULT_PARAMS);
    }

    @Override protected String driverClassName() { return "com.mysql.cj.jdbc.Driver"; }
    @Override protected String storageName() { return "MySQL"; }
    @Override public StorageType type() { return StorageType.MYSQL; }
}
