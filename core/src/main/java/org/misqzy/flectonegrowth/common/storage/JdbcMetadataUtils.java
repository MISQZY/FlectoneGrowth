package org.misqzy.flectonegrowth.common.storage;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Shared {@link DatabaseMetaData} helpers with consistent identifier case normalization
 * and SQL {@code LIKE} wildcard ({@code _}, {@code %}) escaping across H2, MySQL, and MariaDB.
 */
public final class JdbcMetadataUtils {

    private JdbcMetadataUtils() {}

    public static String normalizeIdentifier(DatabaseMetaData meta, String identifier) throws SQLException {
        if (meta.storesUpperCaseIdentifiers()) return identifier.toUpperCase(Locale.ROOT);
        if (meta.storesLowerCaseIdentifiers()) return identifier.toLowerCase(Locale.ROOT);
        return identifier;
    }

    public static String escapeLike(String pattern, String escape) {
        if (escape == null || escape.isEmpty() || pattern == null || pattern.isEmpty()) return pattern;
        char esc = escape.charAt(0);
        StringBuilder sb = new StringBuilder(pattern.length() + 4);
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '_' || c == '%' || c == esc) {
                sb.append(escape);
            }
            sb.append(c);
        }
        return sb.toString();
    }

    public static boolean tableExists(Connection conn, String tableName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        return tableExists(meta, conn.getCatalog(), conn.getSchema(), tableName);
    }

    public static boolean tableExists(DatabaseMetaData meta, String catalog, String schema, String tableName) throws SQLException {
        String escape = meta.getSearchStringEscape();
        String[] types = {"TABLE"};
        String normalized = escapeLike(normalizeIdentifier(meta, tableName), escape);
        try (ResultSet rs = meta.getTables(catalog, schema, normalized, types)) {
            if (rs.next()) return true;
        }
        // Fallback for mixed-case databases where tableName case differs from stores*CaseIdentifiers().
        String upper = escapeLike(tableName.toUpperCase(Locale.ROOT), escape);
        if (!upper.equals(normalized)) {
            try (ResultSet rs = meta.getTables(catalog, schema, upper, types)) {
                if (rs.next()) return true;
            }
        }
        String lower = escapeLike(tableName.toLowerCase(Locale.ROOT), escape);
        if (!lower.equals(normalized) && !lower.equals(upper)) {
            try (ResultSet rs = meta.getTables(catalog, schema, lower, types)) {
                return rs.next();
            }
        }
        return false;
    }

    public static boolean columnExists(Connection conn, String table, String column) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String escape = meta.getSearchStringEscape();
        String tbl = escapeLike(normalizeIdentifier(meta, table), escape);
        String col = escapeLike(normalizeIdentifier(meta, column), escape);
        try (ResultSet rs = meta.getColumns(conn.getCatalog(), conn.getSchema(), tbl, col)) {
            return rs.next();
        }
    }

    public static boolean foreignKeyExists(Connection conn, String table, String fkName) throws SQLException {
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

    public static List<String> primaryKeyColumns(Connection conn, String table) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String tbl = normalizeIdentifier(meta, table);
        List<String> actual = new ArrayList<>();
        try (ResultSet rs = meta.getPrimaryKeys(conn.getCatalog(), conn.getSchema(), tbl)) {
            while (rs.next()) {
                String col = rs.getString("COLUMN_NAME");
                if (col != null) actual.add(col.toLowerCase(Locale.ROOT));
            }
        }
        return actual;
    }
}
