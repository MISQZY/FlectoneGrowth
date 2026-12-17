package org.misqzy.flectonegrowth.common.storage.migration;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Executes already dialect-resolved SQL statements - no dialect knowledge of its own.
 *
 * <p>Runs the whole batch under one transaction so that on H2 (which supports
 * transactional DDL) a step with several statements can't be left half-applied.
 * On MySQL/MariaDB, DDL causes an implicit commit so a partial crash cannot roll
 * back earlier DDL statements; therefore this runner checks {@link DatabaseMetaData}
 * before executing non-idempotent DDL operations ({@code ADD COLUMN}, {@code DROP COLUMN},
 * {@code ADD CONSTRAINT ... FOREIGN KEY}, {@code DROP PRIMARY KEY}, and legacy {@code uuid}
 * backfill queries) so re-running an interrupted step converges cleanly instead of wedging.</p>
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
    private static final Pattern BACKFILL_PLAYER_FROM_UUIDS = Pattern.compile(
            "^INSERT\\s+INTO\\s+\\w+\\s*\\(uuid\\)\\s+SELECT\\s+DISTINCT\\s+uuid\\s+FROM\\s*\\((.+)\\)", Pattern.CASE_INSENSITIVE);
    private static final Pattern SELECT_UUID_FROM = Pattern.compile(
            "SELECT\\s+uuid\\s+FROM\\s+(\\w+)", Pattern.CASE_INSENSITIVE);

    private SchemaMigrationRunner() {}

    public static void run(Connection connection, List<String> statements) throws SQLException {
        boolean originalAutoCommit = connection.getAutoCommit();
        connection.setAutoCommit(false);
        SQLException failure = null;
        try {
            for (String sql : statements) {
                String effectiveSql = prepareIdempotentSql(connection, sql);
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
    private static String prepareIdempotentSql(Connection conn, String sql) throws SQLException {
        String trimmed = sql.trim();

        Matcher addCol = ADD_COLUMN.matcher(trimmed);
        if (addCol.find()) {
            if (columnExists(conn, addCol.group(1), addCol.group(2))) return null;
            return sql;
        }

        Matcher dropCol = DROP_COLUMN.matcher(trimmed);
        if (dropCol.find()) {
            if (!columnExists(conn, dropCol.group(1), dropCol.group(2))) return null;
            return sql;
        }

        Matcher addFk = ADD_FK.matcher(trimmed);
        if (addFk.find()) {
            if (foreignKeyExists(conn, addFk.group(1), addFk.group(2))) return null;
            return sql;
        }

        Matcher updatePlayerId = UPDATE_PLAYER_ID_FROM_UUID.matcher(trimmed);
        if (updatePlayerId.find()) {
            if (!columnExists(conn, updatePlayerId.group(1), "uuid")) return null;
            return sql;
        }

        Matcher swapPk = SWAP_PRIMARY_KEY.matcher(trimmed);
        if (swapPk.find()) {
            List<String> targetCols = parseColumnList(swapPk.group(2));
            if (primaryKeyMatches(conn, swapPk.group(1), targetCols)) return null;
            return sql;
        }

        Matcher backfill = BACKFILL_PLAYER_FROM_UUIDS.matcher(trimmed);
        if (backfill.find()) {
            Matcher tablesMatcher = SELECT_UUID_FROM.matcher(backfill.group(1));
            List<String> remaining = new ArrayList<>();
            while (tablesMatcher.find()) {
                String tbl = tablesMatcher.group(1);
                if (columnExists(conn, tbl, "uuid")) {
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

    private static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String catalog = conn.getCatalog();
        String schema = conn.getSchema();
        String tbl = normalizeIdentifier(meta, table);
        String col = normalizeIdentifier(meta, column);
        try (ResultSet rs = meta.getColumns(catalog, schema, tbl, col)) {
            return rs.next();
        }
    }

    private static boolean foreignKeyExists(Connection conn, String table, String fkName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String tbl = normalizeIdentifier(meta, table);
        try (ResultSet rs = meta.getImportedKeys(conn.getCatalog(), conn.getSchema(), tbl)) {
            while (rs.next()) {
                String name = rs.getString("FK_NAME");
                if (name != null && name.equalsIgnoreCase(fkName)) return true;
            }
            return false;
        }
    }

    private static boolean primaryKeyMatches(Connection conn, String table, List<String> expectedCols) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String tbl = normalizeIdentifier(meta, table);
        List<String> actual = new ArrayList<>();
        try (ResultSet rs = meta.getPrimaryKeys(conn.getCatalog(), conn.getSchema(), tbl)) {
            while (rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (col != null) actual.add(col.toLowerCase(Locale.ROOT));
            }
        }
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

    private static String normalizeIdentifier(DatabaseMetaData meta, String identifier) throws SQLException {
        if (meta.storesUpperCaseIdentifiers()) return identifier.toUpperCase(Locale.ROOT);
        if (meta.storesLowerCaseIdentifiers()) return identifier.toLowerCase(Locale.ROOT);
        return identifier;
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
