package org.misqzy.flectonegrowth.common.storage.migration;

import org.misqzy.flectonegrowth.common.storage.JdbcMetadataUtils;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.logging.Logger;

/**
 * One-time rename of pre-rebrand {@code playergrowth_*} tables (from the plugin's
 * former PlayerGrowth name) into the default {@code flectonegrowth_*} prefix.
 *
 * <p>Intentionally only runs when {@code targetPrefix} is the default
 * {@code flectonegrowth_} prefix: connecting a second server with a custom
 * {@code storage.database.table-prefix} starts an isolated table set rather than
 * hijacking another server's live {@code flectonegrowth_*} tables.</p>
 */
public final class LegacyTableMigration {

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
        boolean isH2 = "H2".equalsIgnoreCase(storageName);

        List<String[]> toRename = new ArrayList<>();
        for (String table : TABLES) {
            String newName = targetPrefix + table;
            if (JdbcMetadataUtils.tableExists(meta, catalog, schema, newName)) continue;
            String oldName = LEGACY_PREFIX + table;
            if (JdbcMetadataUtils.tableExists(meta, catalog, schema, oldName)) {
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
}
