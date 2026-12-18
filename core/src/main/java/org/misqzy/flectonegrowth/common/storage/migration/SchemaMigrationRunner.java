package org.misqzy.flectonegrowth.common.storage.migration;

import org.misqzy.flectonegrowth.common.storage.JdbcMetadataUtils;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes already dialect-resolved SQL statements - no dialect knowledge of its own.
 *
 * <p>On H2, MySQL, and MariaDB alike, DDL statements trigger an implicit commit so a
 * partial failure cannot roll back earlier DDL statements; therefore this runner inspects
 * {@link java.sql.DatabaseMetaData} before executing non-idempotent DDL/backfill operations
 * ({@code ADD COLUMN}, {@code DROP COLUMN}, {@code ADD CONSTRAINT ... FOREIGN KEY},
 * {@code DROP PRIMARY KEY} / {@code ADD PRIMARY KEY}, and legacy {@code uuid} backfill queries)
 * so re-running an interrupted step converges cleanly instead of wedging.</p>
 */
public final class SchemaMigrationRunner {

    private static final int MYSQL_ERR_DUP_KEYNAME = 1061;
    private static final int MYSQL_ERR_DUP_FIELDNAME = 1060;
    private static final int MYSQL_ERR_CANT_DROP_FIELD_OR_KEY = 1091;

    private static final Pattern ADD_COLUMN = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+COLUMN\\s+(\\w+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern DROP_COLUMN = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+DROP\\s+COLUMN\\s+(\\w+)\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_FK = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+CONSTRAINT\\s+(\\w+)\\s+FOREIGN\\s+KEY\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern UPDATE_PLAYER_ID_FROM_UUID = Pattern.compile(
            "^UPDATE\\s+(\\w+)\\s+SET\\s+player_id\\s*=.*\\.uuid\\b", Pattern.CASE_INSENSITIVE);
    private static final Pattern SWAP_PRIMARY_KEY = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+DROP\\s+PRIMARY\\s+KEY\\s*,\\s*ADD\\s+PRIMARY\\s+KEY\\s*\\(([^)]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern DROP_PRIMARY_KEY = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+DROP\\s+PRIMARY\\s+KEY\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern ADD_PRIMARY_KEY = Pattern.compile(
            "^ALTER\\s+TABLE\\s+(\\w+)\\s+ADD\\s+PRIMARY\\s+KEY\\s*\\(([^)]+)\\)\\s*$", Pattern.CASE_INSENSITIVE);
    private static final Pattern BACKFILL_PLAYER_FROM_UUIDS = Pattern.compile(
            "^INSERT\\s+INTO\\s+\\w+\\s*\\(uuid\\)\\s+SELECT\\s+DISTINCT\\s+uuid\\s+FROM\\s*\\(([^)]+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECT_UUID_FROM = Pattern.compile(
            "SELECT\\s+uuid\\s+FROM\\s+(\\w+)", Pattern.CASE_INSENSITIVE);

    private SchemaMigrationRunner() {}

    public static void run(Connection connection, List<String> statements) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        SQLException failure = null;
        try {
            for (int i = 0; i < statements.size(); i++) {
                String sql = statements.get(i);
                String nextSql = (i + 1 < statements.size()) ? statements.get(i + 1) : null;
                String effectiveSql = prepareIdempotentSql(connection, sql, nextSql);
                if (effectiveSql == null) continue;
                try (PreparedStatement statement = connection.prepareStatement(effectiveSql)) {
                    statement.executeUpdate();
                } catch (SQLException e) {
                    if (isIgnorableAlreadyApplied(effectiveSql, e)) {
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

    /**
     * Inspects {@link DatabaseMetaData} for non-idempotent DDL/backfill statements.
     * Returns {@code null} if the statement has already been applied (safe to skip),
     * a rewritten SQL string when a multi-table backfill should only include tables
     * that still have a {@code uuid} column, or the original {@code sql} as-is.
     */
    private static String prepareIdempotentSql(Connection conn, String sql, String nextSql) throws SQLException {
        String trimmed = sql.trim();

        Matcher addCol = ADD_COLUMN.matcher(trimmed);
        if (addCol.find()) {
            if (JdbcMetadataUtils.columnExists(conn, addCol.group(1), addCol.group(2))) return null;
            return sql;
        }

        Matcher dropCol = DROP_COLUMN.matcher(trimmed);
        if (dropCol.find()) {
            if (!JdbcMetadataUtils.columnExists(conn, dropCol.group(1), dropCol.group(2))) return null;
            return sql;
        }

        Matcher addFk = ADD_FK.matcher(trimmed);
        if (addFk.find()) {
            if (JdbcMetadataUtils.foreignKeyExists(conn, addFk.group(1), addFk.group(2))) return null;
            return sql;
        }

        Matcher updatePlayerId = UPDATE_PLAYER_ID_FROM_UUID.matcher(trimmed);
        if (updatePlayerId.find()) {
            if (!JdbcMetadataUtils.columnExists(conn, updatePlayerId.group(1), "uuid")) return null;
            return sql;
        }

        Matcher swapPk = SWAP_PRIMARY_KEY.matcher(trimmed);
        if (swapPk.find()) {
            List<String> targetCols = parseColumnList(swapPk.group(2));
            if (primaryKeyMatches(conn, swapPk.group(1), targetCols)) return null;
            return sql;
        }

        Matcher dropPk = DROP_PRIMARY_KEY.matcher(trimmed);
        if (dropPk.find()) {
            String table = dropPk.group(1);
            List<String> currentPk = JdbcMetadataUtils.primaryKeyColumns(conn, table);
            if (currentPk.isEmpty()) return null;
            // If paired with an immediately following ADD PRIMARY KEY on the same table and the PK
            // already matches the desired columns, skip the drop so retries stay idempotent.
            if (nextSql != null) {
                Matcher nextAddPk = ADD_PRIMARY_KEY.matcher(nextSql.trim());
                if (nextAddPk.find() && nextAddPk.group(1).equalsIgnoreCase(table)) {
                    List<String> targetCols = parseColumnList(nextAddPk.group(2));
                    if (currentPk.size() == targetCols.size() && currentPk.containsAll(targetCols)) {
                        return null;
                    }
                }
            }
            return sql;
        }

        Matcher addPk = ADD_PRIMARY_KEY.matcher(trimmed);
        if (addPk.find()) {
            List<String> targetCols = parseColumnList(addPk.group(2));
            if (primaryKeyMatches(conn, addPk.group(1), targetCols)) return null;
            return sql;
        }

        Matcher backfill = BACKFILL_PLAYER_FROM_UUIDS.matcher(trimmed);
        if (backfill.find()) {
            Matcher tablesMatcher = SELECT_UUID_FROM.matcher(backfill.group(1));
            List<String> remaining = new ArrayList<>();
            while (tablesMatcher.find()) {
                String tbl = tablesMatcher.group(1);
                if (JdbcMetadataUtils.columnExists(conn, tbl, "uuid")) {
                    remaining.add("SELECT uuid FROM " + tbl);
                }
            }
            if (remaining.isEmpty()) return null;
            int openParen = trimmed.indexOf('(');
            // Replace only the inner UNION subquery inside FROM (...)
            int fromParen = trimmed.indexOf("FROM (", openParen);
            if (fromParen >= 0) {
                int start = fromParen + "FROM (".length();
                int end = trimmed.indexOf(") all_uuids", start);
                if (end > start) {
                    return trimmed.substring(0, start) + String.join(" UNION ", remaining) + trimmed.substring(end);
                }
            }
        }

        return sql;
    }

    private static boolean primaryKeyMatches(Connection conn, String table, List<String> expectedCols) throws SQLException {
        List<String> actual = JdbcMetadataUtils.primaryKeyColumns(conn, table);
        return actual.size() == expectedCols.size() && actual.containsAll(expectedCols);
    }

    private static List<String> parseColumnList(String raw) {
        List<String> cols = new ArrayList<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim().toLowerCase(Locale.ROOT);
            if (!trimmed.isEmpty()) cols.add(trimmed);
        }
        return cols;
    }

    private static boolean isIgnorableAlreadyApplied(String sql, SQLException e) {
        String upper = sql.trim().toUpperCase(Locale.ROOT);
        int code = e.getErrorCode();
        if (code == MYSQL_ERR_DUP_KEYNAME && upper.startsWith("CREATE INDEX ")) return true;
        if (code == MYSQL_ERR_DUP_FIELDNAME && upper.contains(" ADD COLUMN ")) return true;
        if (code == MYSQL_ERR_CANT_DROP_FIELD_OR_KEY && upper.contains(" DROP COLUMN ")) return true;
        return false;
    }
}
