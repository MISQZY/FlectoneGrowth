package org.misqzy.flectonegrowth.common.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.storage.migration.LegacyTableMigration;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaVersionStore;

import java.io.File;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Embedded, file-based default storage - zero external setup required.
 * Uses H2's native dialect ({@code MERGE INTO}, {@code BOOLEAN}, {@code VARCHAR_IGNORECASE}).
 */
public final class H2Storage implements Storage {

    private static final int MAX_USERNAME_LENGTH = 32;

    private final Logger logger;
    private final File dataFolder;
    private final String pluginVersion;
    private final TableNames tables;
    private final String upsertSchemaVersionSql;
    private final JdbcDriverProvider driverProvider;
    private volatile HikariDataSource dataSource;

    public H2Storage(Logger logger, File dataFolder, String pluginVersion, String tablePrefix) {
        this(logger, dataFolder, pluginVersion, tablePrefix, JdbcDriverProvider.CLASSPATH);
    }

    public H2Storage(Logger logger, File dataFolder, String pluginVersion, String tablePrefix,
                     JdbcDriverProvider driverProvider) {
        this.logger = logger;
        this.dataFolder = dataFolder;
        this.pluginVersion = pluginVersion;
        this.tables = new TableNames(tablePrefix);
        this.upsertSchemaVersionSql = "MERGE INTO " + tables.schemaVersion() + " (id, version) KEY(id) VALUES (1, ?)";
        this.driverProvider = Objects.requireNonNull(driverProvider, "driverProvider");
    }

    @Override
    public boolean initialize() {
        Driver driver;
        try {
            driver = driverProvider.load(StorageType.H2);
        } catch (Exception | LinkageError e) {
            PluginLog.error(logger, "H2 driver loading", e);
            return false;
        }

        File dbDir = new File(dataFolder, "data");
        //noinspection ResultOfMethodCallIgnored
        dbDir.mkdirs();
        String dbPath = new File(dbDir, "database").getAbsolutePath();
        if (dbPath.indexOf(';') >= 0) {
            logger.warning("H2 database path contains ';' which H2 interprets as URL options: " + dbPath);
        }
        // Embedded single-JVM mode (no AUTO_SERVER TCP socket exposure or container hostname bind failures).
        String jdbcUrl = "jdbc:h2:file:" + dbPath + ";DB_CLOSE_ON_EXIT=FALSE";

        HikariConfig cfg = new HikariConfig();
        cfg.setDataSource(new DriverBackedDataSource(driver, jdbcUrl, new Properties()));
        cfg.setMaximumPoolSize(5);
        cfg.setMinimumIdle(1);
        cfg.setConnectionTimeout(10_000L);
        cfg.setLeakDetectionThreshold(60_000);
        cfg.setPoolName("FlectoneGrowth-H2");

        try {
            dataSource = new HikariDataSource(cfg);
            try (Connection conn = openConnection()) {
                LegacyTableMigration.renameIfNeeded(conn, logger, "H2", tables.prefix());
                if (tableExists(conn, tables.schemaVersion())) {
                    SchemaVersionStore.migrateIfNeeded(conn, StorageType.H2, tables, upsertSchemaVersionSql, pluginVersion, logger, "H2");
                    createTables(conn);
                } else {
                    createTables(conn);
                    SchemaVersionStore.migrateIfNeeded(conn, StorageType.H2, tables, upsertSchemaVersionSql, pluginVersion, logger, "H2");
                }
            }
            if (!testConnection()) {
                closeAndClear();
                return false;
            }
            return true;
        } catch (Exception e) {
            closeAndClear();
            PluginLog.error(logger, "H2 initialisation", e);
            return false;
        }
    }

    private Connection openConnection() throws SQLException {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) {
            throw new SQLException("H2 storage is closed");
        }
        return ds.getConnection();
    }

    private void closeAndClear() {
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

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String escape = meta.getSearchStringEscape();
        String upper = tableName.toUpperCase(Locale.ROOT);
        String escaped = escape == null || escape.isEmpty() ? upper
                : upper.replace("_", escape + "_").replace("%", escape + "%");
        try (ResultSet rs = meta.getTables(conn.getCatalog(), conn.getSchema(), escaped, new String[]{"TABLE"})) {
            return rs.next();
        }
    }

    @Override
    public boolean testConnection() {
        if (dataSource == null || dataSource.isClosed()) return false;
        try (Connection conn = openConnection()) {
            return conn.isValid(5);
        } catch (SQLException e) {
            PluginLog.warn(logger, "H2 connection test", e);
            return false;
        }
    }

    @Override public StorageType type() { return StorageType.H2; }

    @Override
    public void close() {
        closeAndClear();
    }

    private void createTables(Connection conn) throws SQLException {
        // Must exist before the FK-bearing tables below reference it.
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.player() + " (" +
                        "id INT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL UNIQUE, " +
                        "username VARCHAR_IGNORECASE(32))");
        executeUpdate(conn,
                "CREATE INDEX IF NOT EXISTS idx_" + tables.player() + "_username ON " + tables.player() + " (username)");
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.scales() + " (" +
                        "player_id INT PRIMARY KEY, scale DOUBLE NOT NULL, " +
                        "valid BOOLEAN NOT NULL DEFAULT TRUE, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id))");
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.genders() + " (" +
                        "player_id INT PRIMARY KEY, gender_key VARCHAR(32) NOT NULL DEFAULT 'male', " +
                        "valid BOOLEAN NOT NULL DEFAULT TRUE, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id))");
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.growthTime() + " (" +
                        "player_id INT PRIMARY KEY, growth_seconds BIGINT NOT NULL, " +
                        "valid BOOLEAN NOT NULL DEFAULT TRUE, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id))");
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.schemaVersion() + " (id INT PRIMARY KEY, version VARCHAR(32) NOT NULL)");
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.playtime() + " (" +
                        "player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', " +
                        "first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, " +
                        "total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY (player_id, server), " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id))");
    }

    private static void executeUpdate(Connection conn, String sql) throws SQLException {
        try (PreparedStatement statement = conn.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }

    private void ensurePlayerRow(Connection conn, UUID uuid) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "MERGE INTO " + tables.player() + " (uuid) KEY(uuid) VALUES (?)")) {
            stmt.setString(1, uuid.toString());
            stmt.executeUpdate();
        }
    }

    @Override
    public StoredPlayerData loadStoredData(UUID uuid, String server) {
        return SqlOps.loadStoredData(dataSource, tables, uuid, server, logger, "H2");
    }

    @Override
    public Double getCustomScale(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT s.scale FROM " + tables.scales() + " s JOIN " + tables.player() + " p ON s.player_id = p.id " +
                        "WHERE p.uuid = ? AND s.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getDouble("scale"), null,
                logger, "H2", "getCustomScale");
    }

    @Override
    public boolean setCustomScale(UUID uuid, double scale) {
        if (!Double.isFinite(scale)) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "MERGE INTO " + tables.scales() + " (player_id, scale, valid) KEY(player_id) " +
                            "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)")) {
                stmt.setString(1, uuid.toString());
                stmt.setDouble(2, scale);
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 setCustomScale", e);
            return false;
        }
    }

    @Override
    public boolean removeCustomScale(UUID uuid) {
        return SqlOps.update(dataSource,
                "UPDATE " + tables.scales() + " SET valid = FALSE " +
                        "WHERE player_id = (SELECT id FROM " + tables.player() + " WHERE uuid = ?) AND valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                logger, "H2", "removeCustomScale");
    }

    @Override
    public String getGenderKey(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT g.gender_key FROM " + tables.genders() + " g JOIN " + tables.player() + " p ON g.player_id = p.id " +
                        "WHERE p.uuid = ? AND g.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getString("gender_key"), null,
                logger, "H2", "getGenderKey");
    }

    @Override
    public boolean setGenderKey(UUID uuid, String genderKey) {
        if (genderKey == null || genderKey.isBlank()) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "MERGE INTO " + tables.genders() + " (player_id, gender_key, valid) KEY(player_id) " +
                            "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)")) {
                stmt.setString(1, uuid.toString());
                stmt.setString(2, genderKey.toLowerCase(Locale.ROOT));
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 setGenderKey", e);
            return false;
        }
    }

    @Override
    public Long getGrowthTimeSeconds(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT t.growth_seconds FROM " + tables.growthTime() + " t JOIN " + tables.player() + " p ON t.player_id = p.id " +
                        "WHERE p.uuid = ? AND t.valid = TRUE",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getLong("growth_seconds"), null,
                logger, "H2", "getGrowthTimeSeconds");
    }

    @Override
    public boolean setGrowthTimeSeconds(UUID uuid, long seconds) {
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "MERGE INTO " + tables.growthTime() + " (player_id, growth_seconds, valid) KEY(player_id) " +
                            "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)")) {
                stmt.setString(1, uuid.toString());
                stmt.setLong(2, seconds);
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 setGrowthTimeSeconds", e);
            return false;
        }
    }

    @Override
    public PlayTime getPlayTime(UUID uuid, String server) {
        return SqlOps.query(dataSource,
                "SELECT pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions FROM " + tables.playtime() + " pt " +
                        "JOIN " + tables.player() + " p ON pt.player_id = p.id WHERE p.uuid = ? AND pt.server = ?",
                stmt -> {
                    stmt.setString(1, uuid.toString());
                    stmt.setString(2, server);
                },
                rs -> new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"),
                        rs.getLong("total_seconds"), rs.getInt("sessions")),
                null,
                logger, "H2", "getPlayTime");
    }

    @Override
    public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) {
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                ensurePlayerRow(conn, uuid);
                // Lock the parent player row so concurrent recordJoin/addPlayTime on a missing
                // playtime row cannot race in H2 MVStore (FOR UPDATE on 0 rows takes no lock).
                lockPlayerRow(conn, uuid);
                PlayTime existing = selectPlayTimeForUpdate(conn, uuid, server);

                long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                long totalSeconds = existing != null ? existing.total() : 0L;
                int sessions = existing != null ? existing.sessions() + 1 : 1;

                mergePlayTime(conn, uuid, server, firstSeen, lastSeen, totalSeconds, sessions);
                conn.commit();
                return true;
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                throw e;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 recordJoin", e);
            return false;
        }
    }

    @Override
    public boolean checkpointPlayTime(UUID uuid, String server, long deltaSeconds, long nowEpochSeconds) {
        long safeDelta = Math.max(0L, deltaSeconds);
        return SqlOps.update(dataSource,
                "UPDATE " + tables.playtime() + " SET total_seconds = total_seconds + ?, last_seen = GREATEST(last_seen, ?) " +
                        "WHERE player_id = (SELECT id FROM " + tables.player() + " WHERE uuid = ?) AND server = ?",
                stmt -> {
                    stmt.setLong(1, safeDelta);
                    stmt.setLong(2, nowEpochSeconds);
                    stmt.setString(3, uuid.toString());
                    stmt.setString(4, server);
                },
                logger, "H2", "checkpointPlayTime");
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                ensurePlayerRow(conn, uuid);
                lockPlayerRow(conn, uuid);
                PlayTime existing = selectPlayTimeForUpdate(conn, uuid, server);

                long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                long totalSeconds = (existing != null ? existing.total() : 0L) + secondsToAdd;
                int sessions = existing != null ? existing.sessions() : 0;

                mergePlayTime(conn, uuid, server, firstSeen, lastSeen, totalSeconds, sessions);
                conn.commit();
                return true;
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                throw e;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 addPlayTime", e);
            return false;
        }
    }

    @Override
    public int addPlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid,
                                String server, long nowEpochSeconds) {
        if (secondsByUuid.isEmpty()) return 0;
        int committed = 0;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ensurePlayer = conn.prepareStatement(
                    "MERGE INTO " + tables.player() + " (uuid) KEY(uuid) VALUES (?)");
                 PreparedStatement lockPlayer = conn.prepareStatement(
                         "SELECT id FROM " + tables.player() + " WHERE uuid = ? FOR UPDATE");
                 PreparedStatement backfillName = conn.prepareStatement(
                         "UPDATE " + tables.player() + " SET username = ? WHERE uuid = ? AND username IS NULL");
                 PreparedStatement selectPt = conn.prepareStatement(
                         "SELECT pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions FROM " + tables.playtime() + " pt " +
                                 "JOIN " + tables.player() + " p ON pt.player_id = p.id WHERE p.uuid = ? AND pt.server = ? FOR UPDATE");
                 PreparedStatement mergePt = conn.prepareStatement(
                         "MERGE INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) KEY(player_id, server) " +
                                 "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, ?, ?, ?, ?)")) {
                int chunk = 0;
                for (Map.Entry<UUID, Long> entry : secondsByUuid.entrySet()) {
                    long sec = entry.getValue();
                    if (sec <= 0) continue;
                    UUID uuid = entry.getKey();
                    String uuidStr = uuid.toString();
                    ensurePlayer.setString(1, uuidStr);
                    ensurePlayer.executeUpdate();

                    lockPlayer.setString(1, uuidStr);
                    try (ResultSet ignored = lockPlayer.executeQuery()) {}

                    String name = sanitizeUsername(namesByUuid != null ? namesByUuid.get(uuid) : null);
                    if (name != null) {
                        backfillName.setString(1, name);
                        backfillName.setString(2, uuidStr);
                        backfillName.executeUpdate();
                    }

                    selectPt.setString(1, uuidStr);
                    selectPt.setString(2, server);
                    PlayTime existing;
                    try (ResultSet rs = selectPt.executeQuery()) {
                        existing = rs.next()
                                ? new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"), rs.getLong("total_seconds"), rs.getInt("sessions"))
                                : null;
                    }

                    long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                    long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                    long totalSeconds = (existing != null ? existing.total() : 0L) + sec;
                    int sessions = existing != null ? existing.sessions() : 0;

                    mergePt.setString(1, uuidStr);
                    mergePt.setString(2, server);
                    mergePt.setLong(3, firstSeen);
                    mergePt.setLong(4, lastSeen);
                    mergePt.setLong(5, totalSeconds);
                    mergePt.setInt(6, sessions);
                    mergePt.executeUpdate();

                    chunk++;
                    if (chunk >= 250) {
                        conn.commit();
                        committed += chunk;
                        chunk = 0;
                    }
                }
                if (chunk > 0) {
                    conn.commit();
                    committed += chunk;
                }
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                PluginLog.error(logger, "H2 addPlayTimeBatch", e);
                return committed;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 addPlayTimeBatch", e);
            return committed;
        }
        return committed;
    }

    private void lockPlayerRow(Connection conn, UUID uuid) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "SELECT id FROM " + tables.player() + " WHERE uuid = ? FOR UPDATE")) {
            stmt.setString(1, uuid.toString());
            try (ResultSet ignored = stmt.executeQuery()) {}
        }
    }

    private PlayTime selectPlayTimeForUpdate(Connection conn, UUID uuid, String server) throws SQLException {
        try (PreparedStatement select = conn.prepareStatement(
                "SELECT pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions FROM " + tables.playtime() + " pt " +
                        "JOIN " + tables.player() + " p ON pt.player_id = p.id WHERE p.uuid = ? AND pt.server = ? FOR UPDATE")) {
            select.setString(1, uuid.toString());
            select.setString(2, server);
            try (ResultSet rs = select.executeQuery()) {
                return rs.next()
                        ? new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"), rs.getLong("total_seconds"), rs.getInt("sessions"))
                        : null;
            }
        }
    }

    private void mergePlayTime(Connection conn, UUID uuid, String server, long firstSeen, long lastSeen,
                               long totalSeconds, int sessions) throws SQLException {
        try (PreparedStatement merge = conn.prepareStatement(
                "MERGE INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) KEY(player_id, server) " +
                        "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, ?, ?, ?, ?)")) {
            merge.setString(1, uuid.toString());
            merge.setString(2, server);
            merge.setLong(3, firstSeen);
            merge.setLong(4, lastSeen);
            merge.setLong(5, totalSeconds);
            merge.setInt(6, sessions);
            merge.executeUpdate();
        }
    }

    @Override
    public boolean upsertUsername(UUID uuid, String username) {
        String safeName = sanitizeUsername(username);
        if (safeName == null) return false;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement clearStale = conn.prepareStatement(
                        "UPDATE " + tables.player() + " SET username = NULL WHERE username = ? AND uuid <> ?")) {
                    clearStale.setString(1, safeName);
                    clearStale.setString(2, uuid.toString());
                    clearStale.executeUpdate();
                }
                try (PreparedStatement merge = conn.prepareStatement(
                        "MERGE INTO " + tables.player() + " (uuid, username) KEY(uuid) VALUES (?, ?)")) {
                    merge.setString(1, uuid.toString());
                    merge.setString(2, safeName);
                    merge.executeUpdate();
                }
                conn.commit();
                return true;
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                throw e;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 upsertUsername", e);
            return false;
        }
    }

    @Override
    public String getUsername(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT username FROM " + tables.player() + " WHERE uuid = ?",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getString("username"), null,
                logger, "H2", "getUsername");
    }

    @Override
    public UUID findUuidByUsername(String username) {
        String safeName = sanitizeUsername(username);
        if (safeName == null) return null;
        return SqlOps.query(dataSource,
                "SELECT uuid FROM " + tables.player() + " WHERE username = ?",
                stmt -> stmt.setString(1, safeName),
                rs -> parseUuidOrNull(rs.getString("uuid")), null,
                logger, "H2", "findUuidByUsername");
    }

    private UUID parseUuidOrNull(String raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            PluginLog.warn(logger, "H2 malformed UUID '" + raw + "'", e);
            return null;
        }
    }

    private static String sanitizeUsername(String username) {
        if (username == null || username.isBlank()) return null;
        return username.length() <= MAX_USERNAME_LENGTH ? username : username.substring(0, MAX_USERNAME_LENGTH);
    }
}
