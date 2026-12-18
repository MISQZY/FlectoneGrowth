package org.misqzy.flectonegrowth.common.storage;

import com.zaxxer.hikari.HikariDataSource;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.storage.migration.LegacyTableMigration;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaVersionStore;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Shared HikariCP lifecycle, schema initialization, and dialect-agnostic SQL CRUD
 * common to {@link H2Storage} and {@link AbstractSqlStorage} (MySQL / MariaDB).
 *
 * <p>Uses standard SQL {@code TRUE}/{@code FALSE} boolean literals, which work
 * identically on H2 ({@code BOOLEAN}) and MySQL/MariaDB ({@code TINYINT(1)}).</p>
 */
abstract class BaseSqlStorage implements Storage {

    protected static final int MAX_USERNAME_LENGTH = 32;
    protected static final int MAX_GENDER_LENGTH = 32;
    protected static final int MAX_SERVER_LENGTH = 64;

    protected final Logger logger;
    protected final String pluginVersion;
    protected final TableNames tables;
    protected final String upsertSchemaVersionSql;
    protected final JdbcDriverProvider driverProvider;
    protected volatile HikariDataSource dataSource;

    protected BaseSqlStorage(Logger logger, String pluginVersion, String tablePrefix,
                             String upsertSchemaVersionSql, JdbcDriverProvider driverProvider) {
        this.logger = logger;
        this.pluginVersion = pluginVersion;
        this.tables = new TableNames(tablePrefix);
        this.upsertSchemaVersionSql = upsertSchemaVersionSql;
        this.driverProvider = Objects.requireNonNull(driverProvider, "driverProvider");
    }

    protected abstract String storageName();
    protected abstract void createTables(Connection conn) throws SQLException;
    protected abstract void createSchemaVersionTable(Connection conn) throws SQLException;

    protected Connection openConnection() throws SQLException {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) {
            throw new SQLException(storageName() + " storage is closed");
        }
        return ds.getConnection();
    }

    protected void closeAndClear() {
        HikariDataSource ds = this.dataSource;
        this.dataSource = null;
        if (ds != null && !ds.isClosed()) {
            try {
                ds.close();
            } catch (Exception ignored) {
                // Best-effort cleanup on failed init.
            }
        }
    }

    @Override
    public boolean testConnection() {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) return false;
        try (Connection conn = ds.getConnection()) {
            return conn.isValid(5);
        } catch (SQLException e) {
            PluginLog.warn(logger, storageName() + " connection test", e);
            return false;
        }
    }

    @Override
    public void close() {
        closeAndClear();
    }

    /**
     * Runs legacy table renames, detects fresh vs pre-versioned existing schemas,
     * runs pending schema migrations, and ensures all current tables exist.
     */
    protected void initializeSchema(Connection conn) throws SQLException {
        LegacyTableMigration.renameIfNeeded(conn, logger, storageName(), tables.prefix());
        if (JdbcMetadataUtils.tableExists(conn, tables.schemaVersion())) {
            // Existing installation: run pending migrations BEFORE createTables() so
            // current-shape tables don't collide with older migration steps.
            SchemaVersionStore.migrateIfNeeded(conn, type(), tables, upsertSchemaVersionSql, pluginVersion, logger, storageName());
            createTables(conn);
        } else if (hasAnyLegacyDataTable(conn)) {
            // Pre-versioned existing installation missing schema_version: seed 0.0.0 so pending
            // migrations upgrade existing tables instead of silently stamping pluginVersion.
            createSchemaVersionTable(conn);
            try (PreparedStatement stmt = conn.prepareStatement(upsertSchemaVersionSql)) {
                stmt.setString(1, "0.0.0");
                stmt.executeUpdate();
            }
            SchemaVersionStore.migrateIfNeeded(conn, type(), tables, upsertSchemaVersionSql, pluginVersion, logger, storageName());
            createTables(conn);
        } else {
            // Brand-new installation: create tables directly in the current shape, then stamp version.
            createTables(conn);
            SchemaVersionStore.migrateIfNeeded(conn, type(), tables, upsertSchemaVersionSql, pluginVersion, logger, storageName());
        }
    }

    private boolean hasAnyLegacyDataTable(Connection conn) throws SQLException {
        return JdbcMetadataUtils.tableExists(conn, tables.scales())
                || JdbcMetadataUtils.tableExists(conn, tables.genders())
                || JdbcMetadataUtils.tableExists(conn, tables.growthTime());
    }

    protected static void executeUpdate(Connection conn, String sql) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }

    @FunctionalInterface
    protected interface SqlWork<T> {
        T run(Connection conn) throws SQLException;
    }

    protected <T> T inTransaction(SqlWork<T> work) throws SQLException {
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                T result = work.run(conn);
                conn.commit();
                return result;
            } catch (SQLException e) {
                try {
                    conn.rollback();
                } catch (SQLException rb) {
                    e.addSuppressed(rb);
                }
                throw e;
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (SQLException ignored) {
                }
            }
        }
    }

    // -----------------------------------------------------------------------
    // Dialect-agnostic reads and updates
    // -----------------------------------------------------------------------

    @Override
    public StoredPlayerData loadStoredData(UUID uuid, String server) {
        return SqlOps.loadStoredData(dataSource, tables, uuid, sanitizeServer(server), logger, storageName());
    }

    @Override
    public Double getCustomScale(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT s.scale FROM " + tables.scales() + " s JOIN " + tables.player() + " p ON s.player_id = p.id " +
                        "WHERE p.uuid = ? AND s.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getDouble("scale"), null,
                logger, storageName(), "getCustomScale");
    }

    @Override
    public boolean removeCustomScale(UUID uuid) {
        return SqlOps.update(dataSource,
                "UPDATE " + tables.scales() + " SET valid = FALSE " +
                        "WHERE player_id = (SELECT id FROM " + tables.player() + " WHERE uuid = ?) AND valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                logger, storageName(), "removeCustomScale");
    }

    @Override
    public String getGenderKey(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT g.gender_key FROM " + tables.genders() + " g JOIN " + tables.player() + " p ON g.player_id = p.id " +
                        "WHERE p.uuid = ? AND g.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getString("gender_key"), null,
                logger, storageName(), "getGenderKey");
    }

    @Override
    public Long getGrowthTimeSeconds(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT t.growth_seconds FROM " + tables.growthTime() + " t JOIN " + tables.player() + " p ON t.player_id = p.id " +
                        "WHERE p.uuid = ? AND t.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getLong("growth_seconds"), null,
                logger, storageName(), "getGrowthTimeSeconds");
    }

    @Override
    public PlayTime getPlayTime(UUID uuid, String server) {
        String safeServer = sanitizeServer(server);
        return SqlOps.query(dataSource,
                "SELECT pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions FROM " + tables.playtime() + " pt " +
                        "JOIN " + tables.player() + " p ON pt.player_id = p.id WHERE p.uuid = ? AND pt.server = ?",
                stmt -> {
                    stmt.setString(1, uuid.toString());
                    stmt.setString(2, safeServer);
                },
                rs -> new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"),
                        rs.getLong("total_seconds"), rs.getInt("sessions")),
                null,
                logger, storageName(), "getPlayTime");
    }

    @Override
    public boolean checkpointPlayTime(UUID uuid, String server, long deltaSeconds, long nowEpochSeconds) {
        long safeDelta = Math.max(0L, deltaSeconds);
        String safeServer = sanitizeServer(server);
        return SqlOps.update(dataSource,
                "UPDATE " + tables.playtime() + " SET total_seconds = total_seconds + ?, last_seen = GREATEST(last_seen, ?) " +
                        "WHERE player_id = (SELECT id FROM " + tables.player() + " WHERE uuid = ?) AND server = ?",
                stmt -> {
                    stmt.setLong(1, safeDelta);
                    stmt.setLong(2, nowEpochSeconds);
                    stmt.setString(3, uuid.toString());
                    stmt.setString(4, safeServer);
                },
                logger, storageName(), "checkpointPlayTime");
    }

    @Override
    public String getUsername(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT username FROM " + tables.player() + " WHERE uuid = ?",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getString("username"), null,
                logger, storageName(), "getUsername");
    }

    @Override
    public UUID findUuidByUsername(String username) {
        String safeName = sanitizeUsername(username);
        if (safeName == null) return null;
        return SqlOps.query(dataSource,
                "SELECT uuid FROM " + tables.player() + " WHERE username = ?",
                stmt -> stmt.setString(1, safeName),
                rs -> parseUuidOrNull(rs.getString("uuid")), null,
                logger, storageName(), "findUuidByUsername");
    }

    @Override
    public StorageSnapshot exportAll() {
        String playerSql = "SELECT p.uuid, p.username, " +
                "s.scale, s.valid AS s_valid, " +
                "g.gender_key, g.valid AS g_valid, " +
                "gt.growth_seconds, gt.valid AS gt_valid " +
                "FROM " + tables.player() + " p " +
                "LEFT JOIN " + tables.scales() + " s ON s.player_id = p.id " +
                "LEFT JOIN " + tables.genders() + " g ON g.player_id = p.id " +
                "LEFT JOIN " + tables.growthTime() + " gt ON gt.player_id = p.id";
        String playtimeSql = "SELECT p.uuid, pt.server, pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions " +
                "FROM " + tables.playtime() + " pt " +
                "JOIN " + tables.player() + " p ON pt.player_id = p.id";

        try (Connection conn = openConnection()) {
            Map<UUID, Map<String, PlayTime>> playtimesByUuid = new LinkedHashMap<>();
            try (PreparedStatement stmt = conn.prepareStatement(playtimeSql);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    UUID uuid = parseUuidOrNull(rs.getString("uuid"));
                    if (uuid == null) continue;
                    String srv = sanitizeServer(rs.getString("server"));
                    PlayTime pt = new PlayTime(
                            rs.getLong("first_seen"),
                            rs.getLong("last_seen"),
                            rs.getLong("total_seconds"),
                            rs.getInt("sessions"));
                    playtimesByUuid.computeIfAbsent(uuid, k -> new LinkedHashMap<>()).put(srv, pt);
                }
            }

            List<StorageSnapshot.PlayerRecord> records = new ArrayList<>();
            try (PreparedStatement stmt = conn.prepareStatement(playerSql);
                 ResultSet rs = stmt.executeQuery()) {
                while (rs.next()) {
                    UUID uuid = parseUuidOrNull(rs.getString("uuid"));
                    if (uuid == null) continue;
                    String username = sanitizeUsername(rs.getString("username"));
                    Double scale = null;
                    if (rs.getObject("s_valid") != null && rs.getBoolean("s_valid")) {
                        double v = rs.getDouble("scale");
                        if (!rs.wasNull() && Double.isFinite(v)) scale = v;
                    }
                    String gender = null;
                    if (rs.getObject("g_valid") != null && rs.getBoolean("g_valid")) {
                        gender = sanitizeGenderKey(rs.getString("gender_key"));
                    }
                    Long growthSec = null;
                    if (rs.getObject("gt_valid") != null && rs.getBoolean("gt_valid")) {
                        long v = rs.getLong("growth_seconds");
                        if (!rs.wasNull()) growthSec = v;
                    }
                    Map<String, PlayTime> pts = playtimesByUuid.getOrDefault(uuid, Map.of());
                    records.add(new StorageSnapshot.PlayerRecord(uuid, username, scale, gender, growthSec, pts));
                }
            }
            return new StorageSnapshot(records);
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " exportAll", e);
            return null;
        }
    }

    protected UUID parseUuidOrNull(String raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            PluginLog.warn(logger, storageName() + " malformed UUID '" + raw + "'", e);
            return null;
        }
    }

    protected static String sanitizeUsername(String username) {
        if (username == null || username.isBlank()) return null;
        return username.length() <= MAX_USERNAME_LENGTH ? username : username.substring(0, MAX_USERNAME_LENGTH);
    }

    protected static String sanitizeGenderKey(String genderKey) {
        if (genderKey == null) return null;
        String trimmed = genderKey.trim().toLowerCase(Locale.ROOT);
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= MAX_GENDER_LENGTH ? trimmed : trimmed.substring(0, MAX_GENDER_LENGTH);
    }

    protected static String sanitizeServer(String server) {
        if (server == null || server.isEmpty()) return "";
        return server.length() <= MAX_SERVER_LENGTH ? server : server.substring(0, MAX_SERVER_LENGTH);
    }
}
