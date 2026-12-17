package org.misqzy.flectonegrowth.common.storage.migration;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;

/**
 * Executes already dialect-resolved SQL statements - no dialect knowledge of its own.
 *
 * <p>Runs the whole batch under one transaction so that on H2 (which supports
 * transactional DDL) a step with several statements can't be left half-applied.
 * A {@code CREATE INDEX} that fails with MySQL/MariaDB's duplicate-key-name error
 * ({@code 1061}) is treated as already applied.</p>
 */
public final class SchemaMigrationRunner {

    private static final int MYSQL_ERR_DUP_KEYNAME = 1061;

    private SchemaMigrationRunner() {}

    public static void run(Connection connection, List<String> statements) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        SQLException failure = null;
        try {
            for (String sql : statements) {
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.executeUpdate();
                } catch (SQLException e) {
                    if (isIgnorableDuplicateIndex(sql, e)) {
                        continue;
                    }
                    throw e;
                }
            }
            connection.commit();
        } catch (SQLException e) {
            failure = e;
            try {
                connection.rollback();
            } catch (SQLException rollbackEx) {
                e.addSuppressed(rollbackEx);
            }
            throw e;
        } finally {
            try {
                connection.setAutoCommit(originalAutoCommit);
            } catch (SQLException autoCommitEx) {
                if (failure != null) {
                    failure.addSuppressed(autoCommitEx);
                } else {
                    throw autoCommitEx;
                }
            }
        }
    }

    private static boolean isIgnorableDuplicateIndex(String sql, SQLException e) {
        return e.getErrorCode() == MYSQL_ERR_DUP_KEYNAME
                && sql.trim().toUpperCase(Locale.ROOT).startsWith("CREATE INDEX ");
    }
}
