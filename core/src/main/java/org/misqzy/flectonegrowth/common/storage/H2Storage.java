package org.misqzy.flectonegrowth.common.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.log.PluginLog;

import java.io.File;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Map;
import java.util.Properties;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Embedded, file-based default storage - zero external setup required.
 * Uses H2's native dialect ({@code MERGE INTO}, {@code BOOLEAN}, {@code VARCHAR_IGNORECASE}).
 */
public final class H2Storage extends BaseSqlStorage {

    private final File dataFolder;

    public H2Storage(Logger logger, File dataFolder, String pluginVersion, String tablePrefix) {
        this(logger, dataFolder, pluginVersion, tablePrefix, JdbcDriverProvider.CLASSPATH);
    }

    public H2Storage(Logger logger, File dataFolder, String pluginVersion, String tablePrefix,
                     JdbcDriverProvider driverProvider) {
        super(logger, pluginVersion, tablePrefix,
                "MERGE INTO " + new TableNames(tablePrefix).schemaVersion() + " (id, version) KEY(id) VALUES (1, ?)",
                driverProvider);
        this.dataFolder = dataFolder;
    }

    @Override protected String storageName() { return "H2"; }
    @Override public StorageType type() { return StorageType.H2; }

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
                initializeSchema(conn);
            }
            if (!testConnection()) {
                closeAndClear();
                return false;
            }
            return true;
        } catch (Exception | LinkageError e) {
            closeAndClear();
            PluginLog.error(logger, "H2 initialisation", e);
            return false;
        }
    }

    @Override
    protected void createSchemaVersionTable(Connection conn) throws SQLException {
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.schemaVersion() + " (id INT PRIMARY KEY, version VARCHAR(32) NOT NULL)");
    }

    @Override
    protected void createTables(Connection conn) throws SQLException {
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
        createSchemaVersionTable(conn);
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.playtime() + " (" +
                        "player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', " +
                        "first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, " +
                        "total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY (player_id, server), " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id))");
    }

    private void ensurePlayerRow(Connection conn, UUID uuid) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement(
                "MERGE INTO " + tables.player() + " (uuid) KEY(uuid) VALUES (?)")) {
            stmt.setString(1, uuid.toString());
            stmt.executeUpdate();
        }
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
    public boolean setGenderKey(UUID uuid, String genderKey) {
        String safeGender = sanitizeGenderKey(genderKey);
        if (safeGender == null) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "MERGE INTO " + tables.genders() + " (player_id, gender_key, valid) KEY(player_id) " +
                            "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)")) {
                stmt.setString(1, uuid.toString());
                stmt.setString(2, safeGender);
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 setGenderKey", e);
            return false;
        }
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
    public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) {
        String safeServer = sanitizeServer(server);
        try {
            return inTransaction(conn -> {
                ensurePlayerRow(conn, uuid);
                // Lock the parent player row so concurrent recordJoin/addPlayTime on a missing
                // playtime row cannot race in H2 MVStore (FOR UPDATE on 0 rows takes no lock).
                lockPlayerRow(conn, uuid);
                PlayTime existing = selectPlayTimeForUpdate(conn, uuid, safeServer);

                long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                long totalSeconds = existing != null ? existing.total() : 0L;
                int sessions = existing != null ? existing.sessions() + 1 : 1;

                mergePlayTime(conn, uuid, safeServer, firstSeen, lastSeen, totalSeconds, sessions);
                return true;
            });
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 recordJoin", e);
            return false;
        }
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        String safeServer = sanitizeServer(server);
        try {
            return inTransaction(conn -> {
                ensurePlayerRow(conn, uuid);
                lockPlayerRow(conn, uuid);
                PlayTime existing = selectPlayTimeForUpdate(conn, uuid, safeServer);

                long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                long totalSeconds = (existing != null ? existing.total() : 0L) + secondsToAdd;
                int sessions = existing != null ? existing.sessions() : 0;

                mergePlayTime(conn, uuid, safeServer, firstSeen, lastSeen, totalSeconds, sessions);
                return true;
            });
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 addPlayTime", e);
            return false;
        }
    }

    @Override
    public int mergePlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid,
                                  String server, long nowEpochSeconds) {
        if (secondsByUuid == null || secondsByUuid.isEmpty()) return 0;
        String safeServer = sanitizeServer(server);
        int committed = 0;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ensurePlayer = conn.prepareStatement(
                    "MERGE INTO " + tables.player() + " (uuid) KEY(uuid) VALUES (?)");
                 PreparedStatement lockPlayer = conn.prepareStatement(
                         "SELECT id FROM " + tables.player() + " WHERE uuid = ? FOR UPDATE");
                 PreparedStatement clearStaleName = conn.prepareStatement(
                         "UPDATE " + tables.player() + " SET username = NULL WHERE username = ? AND uuid <> ?");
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
                    Long rawSec = entry.getValue();
                    if (rawSec == null || rawSec <= 0L) continue;
                    UUID uuid = entry.getKey();
                    if (uuid == null) continue;
                    String uuidStr = uuid.toString();
                    ensurePlayer.setString(1, uuidStr);
                    ensurePlayer.executeUpdate();

                    lockPlayer.setString(1, uuidStr);
                    try (ResultSet ignored = lockPlayer.executeQuery()) {}

                    String name = sanitizeUsername(namesByUuid != null ? namesByUuid.get(uuid) : null);
                    if (name != null) {
                        clearStaleName.setString(1, name);
                        clearStaleName.setString(2, uuidStr);
                        clearStaleName.executeUpdate();
                        backfillName.setString(1, name);
                        backfillName.setString(2, uuidStr);
                        backfillName.executeUpdate();
                    }

                    selectPt.setString(1, uuidStr);
                    selectPt.setString(2, safeServer);
                    PlayTime existing;
                    try (ResultSet rs = selectPt.executeQuery()) {
                        existing = rs.next()
                                ? new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"), rs.getLong("total_seconds"), rs.getInt("sessions"))
                                : null;
                    }

                    long firstSeen = existing != null ? existing.first() : nowEpochSeconds;
                    long lastSeen = existing != null ? Math.max(existing.last(), nowEpochSeconds) : nowEpochSeconds;
                    long totalSeconds = Math.max(existing != null ? existing.total() : 0L, rawSec);
                    int sessions = existing != null ? existing.sessions() : 0;

                    mergePt.setString(1, uuidStr);
                    mergePt.setString(2, safeServer);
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
                PluginLog.error(logger, "H2 mergePlayTimeBatch", e);
                return committed;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 mergePlayTimeBatch", e);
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
        try {
            return inTransaction(conn -> {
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
                return true;
            });
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 upsertUsername", e);
            return false;
        }
    }

    @Override
    public int importSnapshot(StorageSnapshot snapshot) {
        if (snapshot == null || snapshot.players().isEmpty()) return 0;
        int imported = 0;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement ensurePlayer = conn.prepareStatement(
                    "MERGE INTO " + tables.player() + " (uuid) KEY(uuid) VALUES (?)");
                 PreparedStatement clearStaleName = conn.prepareStatement(
                         "UPDATE " + tables.player() + " SET username = NULL WHERE username = ? AND uuid <> ?");
                 PreparedStatement setName = conn.prepareStatement(
                         "UPDATE " + tables.player() + " SET username = ? WHERE uuid = ?");
                 PreparedStatement mergeScale = conn.prepareStatement(
                         "MERGE INTO " + tables.scales() + " (player_id, scale, valid) KEY(player_id) " +
                                 "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)");
                 PreparedStatement mergeGender = conn.prepareStatement(
                         "MERGE INTO " + tables.genders() + " (player_id, gender_key, valid) KEY(player_id) " +
                                 "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)");
                 PreparedStatement mergeGrowthTime = conn.prepareStatement(
                         "MERGE INTO " + tables.growthTime() + " (player_id, growth_seconds, valid) KEY(player_id) " +
                                 "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, TRUE)");
                 PreparedStatement selectPt = conn.prepareStatement(
                         "SELECT pt.first_seen, pt.last_seen, pt.total_seconds, pt.sessions FROM " + tables.playtime() + " pt " +
                                 "JOIN " + tables.player() + " p ON pt.player_id = p.id WHERE p.uuid = ? AND pt.server = ? FOR UPDATE");
                 PreparedStatement mergePt = conn.prepareStatement(
                         "MERGE INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) KEY(player_id, server) " +
                                 "VALUES ((SELECT id FROM " + tables.player() + " WHERE uuid = ?), ?, ?, ?, ?, ?)")) {
                int chunk = 0;
                for (StorageSnapshot.PlayerRecord rec : snapshot.players()) {
                    if (rec == null || rec.uuid() == null) continue;
                    String uuidStr = rec.uuid().toString();

                    ensurePlayer.setString(1, uuidStr);
                    ensurePlayer.executeUpdate();

                    String name = sanitizeUsername(rec.username());
                    if (name != null) {
                        clearStaleName.setString(1, name);
                        clearStaleName.setString(2, uuidStr);
                        clearStaleName.executeUpdate();
                        setName.setString(1, name);
                        setName.setString(2, uuidStr);
                        setName.executeUpdate();
                    }

                    if (rec.customScale() != null && Double.isFinite(rec.customScale())) {
                        mergeScale.setString(1, uuidStr);
                        mergeScale.setDouble(2, rec.customScale());
                        mergeScale.executeUpdate();
                    }

                    String gender = sanitizeGenderKey(rec.genderKey());
                    if (gender != null) {
                        mergeGender.setString(1, uuidStr);
                        mergeGender.setString(2, gender);
                        mergeGender.executeUpdate();
                    }

                    if (rec.growthSeconds() != null) {
                        mergeGrowthTime.setString(1, uuidStr);
                        mergeGrowthTime.setLong(2, rec.growthSeconds());
                        mergeGrowthTime.executeUpdate();
                    }

                    for (Map.Entry<String, PlayTime> ptEntry : rec.playtimes().entrySet()) {
                        PlayTime pt = ptEntry.getValue();
                        if (pt == null) continue;
                        String safeServer = sanitizeServer(ptEntry.getKey());
                        selectPt.setString(1, uuidStr);
                        selectPt.setString(2, safeServer);
                        PlayTime existing;
                        try (ResultSet rs = selectPt.executeQuery()) {
                            existing = rs.next()
                                    ? new PlayTime(rs.getLong("first_seen"), rs.getLong("last_seen"), rs.getLong("total_seconds"), rs.getInt("sessions"))
                                    : null;
                        }
                        long firstSeen = existing != null && existing.first() > 0L
                                ? (pt.first() > 0L ? Math.min(existing.first(), pt.first()) : existing.first())
                                : pt.first();
                        long lastSeen = existing != null ? Math.max(existing.last(), pt.last()) : pt.last();
                        long total = existing != null ? Math.max(existing.total(), pt.total()) : pt.total();
                        int sessions = existing != null ? Math.max(existing.sessions(), pt.sessions()) : pt.sessions();

                        mergePt.setString(1, uuidStr);
                        mergePt.setString(2, safeServer);
                        mergePt.setLong(3, firstSeen);
                        mergePt.setLong(4, lastSeen);
                        mergePt.setLong(5, total);
                        mergePt.setInt(6, sessions);
                        mergePt.executeUpdate();
                    }

                    chunk++;
                    if (chunk >= 250) {
                        conn.commit();
                        imported += chunk;
                        chunk = 0;
                    }
                }
                if (chunk > 0) {
                    conn.commit();
                    imported += chunk;
                }
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                PluginLog.error(logger, "H2 importSnapshot", e);
                return -1;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, "H2 importSnapshot", e);
            return -1;
        }
        return imported;
    }
}
