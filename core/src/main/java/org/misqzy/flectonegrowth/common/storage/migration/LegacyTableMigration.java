package org.misqzy.flectonegrowth.common.storage.migration;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Locale;
import java.util.logging.Logger;

/**
 * One-time rename of this project's tables to whichever prefix is currently
 * configured (see {@code storage.database.table-prefix},
 * {@link org.misqzy.flectonegrowth.common.storage.TableNames}) from either of
 * the two prefixes an existing install's tables might still carry: the
 * pre-rebrand {@code playergrowth_*} name (the plugin used to be named
 * PlayerGrowth) or this project's own historical default,
 * {@code flectonegrowth_*} (an install that ran with the default before a
 * custom prefix was configured for the first time). Every
 * {@code CREATE TABLE IF NOT EXISTS} in
 * {@link org.misqzy.flectonegrowth.common.storage.AbstractSqlStorage} and
 * {@link org.misqzy.flectonegrowth.common.storage.H2Storage} targets the
 * currently-configured name; without this step, an upgrading install (or one
 * that just changed its table prefix) would find none of its tables under
 * that name, silently create empty ones, and orphan every existing player's
 * data under whichever old name it's still sitting under.
 *
 * <p>{@code ALTER TABLE x RENAME TO y} is one of the few DDL statements
 * whose syntax is identical across MySQL, MariaDB, and H2, so a single
 * dialect-agnostic statement covers all three backends here - no need to
 * branch on {@link org.misqzy.flectonegrowth.common.storage.StorageType}
 * the way the CRUD SQL and {@link SchemaMigrations} steps do elsewhere.
 * Existence is checked via {@link DatabaseMetaData} rather than attempting
 * the rename and swallowing the failure, since a bare "did it fail because
 * the old table is missing, or for some other reason" is not something a
 * caught {@link SQLException} lets this reliably tell apart.</p>
 */
public final class LegacyTableMigration {

    /**
     * Only the historical pre-rebrand prefix is auto-renamed, and only into the
     * default {@code flectonegrowth_} prefix - never hijack another server's live
     * {@code flectonegrowth_*} tables when a second server connects to a shared DB
     * with a custom {@code table-prefix} for isolation.
     */
    private static final String LEGACY_PREFIX = "playergrowth_";
    private static final String DEFAULT_PREFIX = "flectonegrowth_";

    /** Parent {@code player} table MUST be renamed first so child FK references stay aligned. */
    private static final List<String> TABLES = List.of(
            "player", "scales", "genders", "growth_time", "schema_version", "playtime");

    private LegacyTableMigration() {}

    public static void renameIfNeeded(Connection conn, Logger logger, String storageName, String targetPrefix) throws SQLException {
        if (!DEFAULT_PREFIX.equals(targetPrefix)) return;

        DatabaseMetaData meta = conn.getMetaData();
        String catalog = conn.getCatalog();
        String schema = conn.getSchema();
        String escape = meta.getSearchStringEscape();
        boolean isH2 = "H2".equalsIgnoreCase(storageName);

        java.util.List<String[]> toRename = new java.util.ArrayList<>();
        for (String table : TABLES) {
            String newName = targetPrefix + table;
            if (tableExists(meta, catalog, schema, escape, newName)) continue;
            String oldName = LEGACY_PREFIX + table;
            if (tableExists(meta, catalog, schema, escape, oldName)) {
                toRename.add(new String[]{table, oldName, newName});
            }
        }
        if (toRename.isEmpty()) return;

        if (isH2) {
            try (Statement stmt = conn.createStatement()) {
                for (String[] pair : toRename) {
                    stmt.executeUpdate("ALTER TABLE " + pair[1] + " RENAME TO " + pair[2]);
                    if ("player".equals(pair[0])) {
                        // Drop the old-prefixed index name on H2 so createTables() builds a single cleanly named index.
                        stmt.executeUpdate("DROP INDEX IF EXISTS idx_" + pair[1] + "_username");
                    }
                    logger.info(storageName + ": renamed table " + pair[1] + " to " + pair[2]);
                }
            }
        } else {
            // Single atomic RENAME TABLE statement on MySQL/MariaDB so a partial failure can't leave split prefixes.
            StringBuilder sql = new StringBuilder("RENAME TABLE ");
            for (int i = 0; i < toRename.size(); i++) {
                if (i > 0) sql.append(", ");
                sql.append(toRename.get(i)[1]).append(" TO ").append(toRename.get(i)[2]);
            }
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate(sql.toString());
            }
            for (String[] pair : toRename) {
                logger.info(storageName + ": renamed table " + pair[1] + " to " + pair[2]);
            }
        }
    }

    /**
     * Scopes lookup strictly to the active catalog/schema and TABLE objects,
     * escaping SQL {@code LIKE} wildcards ({@code _}, {@code %}) so underscores
     * in prefixes match literally and MySQL never matches tables in sibling databases.
     */
    private static boolean tableExists(DatabaseMetaData meta, String catalog, String schema,
                                       String escape, String tableName) throws SQLException {
        String[] types = {"TABLE"};
        String escaped = escapeLike(tableName, escape);
        try (ResultSet rs = meta.getTables(catalog, schema, escaped, types)) {
            if (rs.next()) return true;
        }
        String upper = escapeLike(tableName.toUpperCase(Locale.ROOT), escape);
        if (!upper.equals(escaped)) {
            try (ResultSet rs = meta.getTables(catalog, schema, upper, types)) {
                return rs.next();
            }
        }
        return false;
    }

    private static String escapeLike(String pattern, String escape) {
        if (escape == null || escape.isEmpty()) return pattern;
        StringBuilder sb = new StringBuilder(pattern.length() + 4);
        for (int i = 0; i < pattern.length(); i++) {
            char c = pattern.charAt(i);
            if (c == '_' || c == '%') sb.append(escape);
            sb.append(c);
        }
        return sb.toString();
    }
}
