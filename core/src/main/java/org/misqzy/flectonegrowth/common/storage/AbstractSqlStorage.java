package org.misqzy.flectonegrowth.common.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.log.PluginLog;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Shared JDBC/HikariCP plumbing for the MySQL and MariaDB backends.
 */
public abstract class AbstractSqlStorage extends BaseSqlStorage {

    private static final int INIT_LOCK_TIMEOUT_SECONDS = 30;
    private static final String SQLSTATE_DEADLOCK = "40001";
    private static final String TABLE_SUFFIX = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";

    private static final Pattern SAFE_HOST_PATTERN = Pattern.compile(
            "^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*|\\[[0-9A-Fa-f:.]+\\])$");
    /**
     * Strict allowlist of safe MySQL / MariaDB Connector/J query parameters.
     * Deliberately excludes every parameter that loads classes/SPIs, opens local
     * files/keystores/sockets, enables deserialization or multi-queries, executes
     * arbitrary session SQL, or overrides configured DB credentials.
     */
    private static final Set<String> ALLOWED_JDBC_PARAMS = Set.of(
            // TLS / SSL negotiation (no local file/keystore paths)
            "usessl",
            "sslmode",
            "requiressl",
            "verifyservercertificate",
            "allowpublickeyretrieval",
            "enabledtlsprotocols",
            "tlsversions",
            "enabledtlsciphersuites",
            // Encoding & timezone
            "characterencoding",
            "useunicode",
            "connectioncollation",
            "servertimezone",
            "timezone",
            "forceconnectiontimezonetosession",
            // Timeouts & TCP tuning
            "connecttimeout",
            "sockettimeout",
            "tcpkeepalive",
            "tcpnodelay",
            "usecompression",
            // Prepared statements, batching, and safe type mapping
            "rewritebatchedstatements",
            "cacheprepstmts",
            "prepstmtcachesize",
            "prepstmtcachesqllimit",
            "useserverprepstmts",
            "uselocalsessionstate",
            "cacheresultsetmetadata",
            "cacheserverconfiguration",
            "elidesetautocommits",
            "maintaintimestats",
            "usebulkstmts",
            "autoreconnect",
            "zerodatetimebehavior",
            "tinyint1isbit",
            "transformedbitisboolean"
    );

    private final SqlConnectionSettings settings;

    protected AbstractSqlStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion) {
        this(logger, settings, pluginVersion, JdbcDriverProvider.CLASSPATH);
    }

    protected AbstractSqlStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion,
                                 JdbcDriverProvider driverProvider) {
        super(logger, pluginVersion, settings.tablePrefix(),
                "INSERT INTO " + new TableNames(settings.tablePrefix()).schemaVersion()
                        + " (id, version) VALUES (1, ?) ON DUPLICATE KEY UPDATE version = VALUES(version)",
                driverProvider);
        this.settings = settings;
    }

    protected abstract String buildJdbcUrl(SqlConnectionSettings settings);

    protected static String buildSanitizedJdbcUrl(String schemePrefix, SqlConnectionSettings settings, String defaultParams) {
        String host = settings.host() == null ? "" : settings.host().trim();
        if (host.isEmpty() || !SAFE_HOST_PATTERN.matcher(host).matches()) {
            throw new IllegalArgumentException("Invalid database host: '" + settings.host() + "'");
        }
        String database = settings.database() == null ? "" : settings.database().trim();
        if (database.isEmpty() || containsAny(database, '/', '?', '&', '#', '%', ';', ' ', '\t', '\r', '\n')) {
            throw new IllegalArgumentException("Invalid database name: '" + settings.database() + "'");
        }
        int port = settings.port();
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Invalid database port: " + port);
        }
        String rawParams = settings.params() == null ? "" : settings.params().trim();
        while (rawParams.startsWith("?")) rawParams = rawParams.substring(1);
        String params = validateParams(rawParams.isEmpty() ? defaultParams : rawParams);
        return schemePrefix + host + ":" + port + "/" + database + "?" + params;
    }

    private static String validateParams(String params) {
        if (containsAny(params, '\r', '\n', '#', ';')) {
            throw new IllegalArgumentException("Disallowed control character in storage.database.params");
        }
        for (String pair : params.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawKey = (eq < 0 ? pair : pair.substring(0, eq)).trim();
            if (rawKey.isEmpty()) {
                throw new IllegalArgumentException("Empty JDBC parameter key in storage.database.params");
            }
            if (rawKey.indexOf('%') >= 0) {
                throw new IllegalArgumentException("Percent-encoded JDBC parameter keys are disallowed: '" + rawKey + "'");
            }
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Malformed JDBC parameter key: '" + rawKey + "'", e);
            }
            if (!ALLOWED_JDBC_PARAMS.contains(decodedKey)) {
                throw new IllegalArgumentException("Disallowed or unknown JDBC parameter in storage.database.params: '" + decodedKey + "'");
            }
        }
        return params;
    }

    private static boolean containsAny(String s, char... forbidden) {
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            for (char f : forbidden) {
                if (c == f) return true;
            }
        }
        return false;
    }

    @Override
    public boolean initialize() {
        try {
            Driver driver = driverProvider.load(type());
            String jdbcUrl = buildJdbcUrl(settings);
            Properties props = new Properties();
            if (settings.username() != null) props.setProperty("user", settings.username());
            if (settings.password() != null) props.setProperty("password", settings.password());
            props.setProperty("cachePrepStmts", "true");
            props.setProperty("prepStmtCacheSize", "250");
            props.setProperty("prepStmtCacheSqlLimit", "2048");
            props.setProperty("useServerPrepStmts", "true");

            HikariConfig cfg = new HikariConfig();
            cfg.setDataSource(new DriverBackedDataSource(driver, jdbcUrl, props));
            int maxPool = Math.max(1, settings.maxPoolSize());
            int minIdle = Math.max(0, Math.min(settings.minIdle(), maxPool));
            cfg.setMaximumPoolSize(maxPool);
            cfg.setMinimumIdle(minIdle);
            cfg.setConnectionTimeout(Math.max(250L, settings.connectionTimeoutMs()));
            cfg.setIdleTimeout(Math.max(0L, settings.idleTimeoutMs()));
            long maxLifetime = settings.maxLifetimeMs();
            cfg.setMaxLifetime(maxLifetime > 0L ? Math.max(30_000L, maxLifetime) : 0L);
            cfg.setLeakDetectionThreshold(60_000);
            cfg.setPoolName("FlectoneGrowth-" + storageName());

            dataSource = new HikariDataSource(cfg);
            runLockedInitialization();
            if (!testConnection()) {
                closeAndClear();
                return false;
            }
            return true;
        } catch (Exception | LinkageError e) {
            closeAndClear();
            PluginLog.error(logger, storageName() + " initialisation", e);
            return false;
        }
    }

    /**
     * Runs legacy table renames, schema creation, and schema migrations on a
     * single connection guarded by a MySQL/MariaDB session advisory lock so
     * sibling servers booting simultaneously never race on DDL.
     */
    private void runLockedInitialization() throws SQLException {
        String lockName = "fg_init_" + settings.database() + "_" + tables.prefix();
        if (lockName.length() > 64) lockName = lockName.substring(0, 64);

        try (Connection conn = openConnection()) {
            boolean locked = acquireAdvisoryLock(conn, lockName);
            if (!locked) {
                throw new SQLException("Timed out waiting for distributed schema migration lock '" + lockName + "'");
            }
            try {
                initializeSchema(conn);
            } finally {
                releaseAdvisoryLock(conn, lockName);
            }
        }
    }

    private static boolean acquireAdvisoryLock(Connection conn, String lockName) throws SQLException {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT GET_LOCK(?, ?)")) {
            stmt.setString(1, lockName);
            stmt.setInt(2, INIT_LOCK_TIMEOUT_SECONDS);
            try (ResultSet rs = stmt.executeQuery()) {
                return rs.next() && rs.getInt(1) == 1;
            }
        }
    }

    private void releaseAdvisoryLock(Connection conn, String lockName) {
        try (PreparedStatement stmt = conn.prepareStatement("SELECT RELEASE_LOCK(?)")) {
            stmt.setString(1, lockName);
            try (ResultSet ignored = stmt.executeQuery()) {
                // ResultSet closed cleanly
            }
        } catch (SQLException e) {
            PluginLog.warn(logger, storageName() + " release migration lock", e);
        }
    }

    @Override
    protected void createSchemaVersionTable(Connection conn) throws SQLException {
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.schemaVersion() + " (" +
                        "id INT PRIMARY KEY, version VARCHAR(32) NOT NULL" + TABLE_SUFFIX);
    }

    @Override
    protected void createTables(Connection conn) throws SQLException {
        // Must exist before the FK-bearing tables below reference it.
        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.player() + " (" +
                        "id INT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL UNIQUE, " +
                        "username VARCHAR(32), INDEX idx_player_username (username)" + TABLE_SUFFIX);

        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.scales() + " (" +
                        "player_id INT PRIMARY KEY, scale DOUBLE NOT NULL, valid TINYINT(1) NOT NULL DEFAULT 1, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id)" + TABLE_SUFFIX);

        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.genders() + " (" +
                        "player_id INT PRIMARY KEY, gender_key VARCHAR(32) NOT NULL DEFAULT 'male', valid TINYINT(1) NOT NULL DEFAULT 1, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id)" + TABLE_SUFFIX);

        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.growthTime() + " (" +
                        "player_id INT PRIMARY KEY, growth_seconds BIGINT NOT NULL, valid TINYINT(1) NOT NULL DEFAULT 1, " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id)" + TABLE_SUFFIX);

        createSchemaVersionTable(conn);

        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.playtime() + " (" +
                        "player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', " +
                        "first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, " +
                        "total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, " +
                        "PRIMARY KEY (player_id, server), " +
                        "FOREIGN KEY (player_id) REFERENCES " + tables.player() + "(id)" + TABLE_SUFFIX);
    }

    /**
     * Ensures {@code uuid}'s player row exists without burning InnoDB
     * {@code AUTO_INCREMENT} IDs on every write (checks with {@code SELECT} first).
     */
    private void ensurePlayerRow(Connection conn, UUID uuid) throws SQLException {
        String uuidStr = uuid.toString();
        try (PreparedStatement check = conn.prepareStatement(
                "SELECT id FROM " + tables.player() + " WHERE uuid = ?")) {
            check.setString(1, uuidStr);
            try (ResultSet rs = check.executeQuery()) {
                if (rs.next()) return;
            }
        }
        try (PreparedStatement stmt = conn.prepareStatement(
                "INSERT IGNORE INTO " + tables.player() + " (uuid) VALUES (?)")) {
            stmt.setString(1, uuidStr);
            stmt.executeUpdate();
        }
    }

    @Override
    public boolean setCustomScale(UUID uuid, double scale) {
        if (!Double.isFinite(scale)) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.scales() + " (player_id, scale, valid) " +
                            "SELECT id, ?, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE scale = VALUES(scale), valid = 1")) {
                stmt.setDouble(1, scale);
                stmt.setString(2, uuid.toString());
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " setCustomScale", e);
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
                    "INSERT INTO " + tables.genders() + " (player_id, gender_key, valid) " +
                            "SELECT id, ?, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE gender_key = VALUES(gender_key), valid = 1")) {
                stmt.setString(1, safeGender);
                stmt.setString(2, uuid.toString());
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " setGenderKey", e);
            return false;
        }
    }

    @Override
    public boolean setGrowthTimeSeconds(UUID uuid, long seconds) {
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.growthTime() + " (player_id, growth_seconds, valid) " +
                            "SELECT id, ?, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE growth_seconds = VALUES(growth_seconds), valid = 1")) {
                stmt.setLong(1, seconds);
                stmt.setString(2, uuid.toString());
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " setGrowthTimeSeconds", e);
            return false;
        }
    }

    @Override
    public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) {
        String safeServer = sanitizeServer(server);
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                            "SELECT id, ?, ?, ?, 0, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), sessions = sessions + 1")) {
                stmt.setString(1, safeServer);
                stmt.setLong(2, nowEpochSeconds);
                stmt.setLong(3, nowEpochSeconds);
                stmt.setString(4, uuid.toString());
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " recordJoin", e);
            return false;
        }
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        String safeServer = sanitizeServer(server);
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                            "SELECT id, ?, ?, ?, ?, 0 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), total_seconds = total_seconds + VALUES(total_seconds)")) {
                stmt.setString(1, safeServer);
                stmt.setLong(2, nowEpochSeconds);
                stmt.setLong(3, nowEpochSeconds);
                stmt.setLong(4, secondsToAdd);
                stmt.setString(5, uuid.toString());
                stmt.executeUpdate();
            }
            return true;
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " addPlayTime", e);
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
            try (PreparedStatement insertPlayer = conn.prepareStatement(
                    "INSERT INTO " + tables.player() + " (uuid, username) VALUES (?, ?) " +
                            "ON DUPLICATE KEY UPDATE username = COALESCE(username, VALUES(username))");
                 PreparedStatement mergePt = conn.prepareStatement(
                         "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                                 "SELECT id, ?, ?, ?, ?, 0 FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), total_seconds = GREATEST(total_seconds, VALUES(total_seconds))")) {
                int batchCount = 0;
                for (Map.Entry<UUID, Long> entry : secondsByUuid.entrySet()) {
                    Long rawSec = entry.getValue();
                    if (rawSec == null || rawSec <= 0L) continue;
                    UUID uuid = entry.getKey();
                    if (uuid == null) continue;
                    String uuidStr = uuid.toString();
                    String name = sanitizeUsername(namesByUuid != null ? namesByUuid.get(uuid) : null);

                    insertPlayer.setString(1, uuidStr);
                    insertPlayer.setString(2, name);
                    insertPlayer.addBatch();

                    mergePt.setString(1, safeServer);
                    mergePt.setLong(2, nowEpochSeconds);
                    mergePt.setLong(3, nowEpochSeconds);
                    mergePt.setLong(4, rawSec);
                    mergePt.setString(5, uuidStr);
                    mergePt.addBatch();

                    batchCount++;
                    if (batchCount >= 250) {
                        insertPlayer.executeBatch();
                        mergePt.executeBatch();
                        conn.commit();
                        committed += batchCount;
                        batchCount = 0;
                    }
                }
                if (batchCount > 0) {
                    insertPlayer.executeBatch();
                    mergePt.executeBatch();
                    conn.commit();
                    committed += batchCount;
                }
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                PluginLog.error(logger, storageName() + " mergePlayTimeBatch", e);
                return committed;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " mergePlayTimeBatch", e);
            return committed;
        }
        return committed;
    }

    /**
     * Checks whether the row already holds {@code safeName} before starting a write transaction
     * (avoiding InnoDB {@code AUTO_INCREMENT} ID burn on every join), updates by PK when present,
     * and retries once on InnoDB deadlock ({@code SQLState 40001}).
     */
    @Override
    public boolean upsertUsername(UUID uuid, String username) {
        String safeName = sanitizeUsername(username);
        if (safeName == null) return false;
        String uuidStr = uuid.toString();

        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                return inTransaction(conn -> {
                    Integer existingId = null;
                    String existingName = null;
                    try (PreparedStatement sel = conn.prepareStatement(
                            "SELECT id, username FROM " + tables.player() + " WHERE uuid = ?")) {
                        sel.setString(1, uuidStr);
                        try (ResultSet rs = sel.executeQuery()) {
                            if (rs.next()) {
                                existingId = rs.getInt("id");
                                existingName = rs.getString("username");
                            }
                        }
                    }

                    boolean staleOwnerExists = false;
                    try (PreparedStatement checkStale = conn.prepareStatement(
                            "SELECT id FROM " + tables.player() + " WHERE username = ? AND uuid <> ? LIMIT 1")) {
                        checkStale.setString(1, safeName);
                        checkStale.setString(2, uuidStr);
                        try (ResultSet rs = checkStale.executeQuery()) {
                            staleOwnerExists = rs.next();
                        }
                    }

                    if (existingId != null && safeName.equals(existingName) && !staleOwnerExists) {
                        return true;
                    }

                    if (staleOwnerExists) {
                        try (PreparedStatement clearStale = conn.prepareStatement(
                                "UPDATE " + tables.player() + " SET username = NULL WHERE username = ? AND uuid <> ?")) {
                            clearStale.setString(1, safeName);
                            clearStale.setString(2, uuidStr);
                            clearStale.executeUpdate();
                        }
                    }

                    if (existingId != null) {
                        try (PreparedStatement update = conn.prepareStatement(
                                "UPDATE " + tables.player() + " SET username = ? WHERE id = ?")) {
                            update.setString(1, safeName);
                            update.setInt(2, existingId);
                            update.executeUpdate();
                        }
                    } else {
                        try (PreparedStatement insert = conn.prepareStatement(
                                "INSERT INTO " + tables.player() + " (uuid, username) VALUES (?, ?) " +
                                        "ON DUPLICATE KEY UPDATE username = VALUES(username)")) {
                            insert.setString(1, uuidStr);
                            insert.setString(2, safeName);
                            insert.executeUpdate();
                        }
                    }
                    return true;
                });
            } catch (SQLException e) {
                if (attempt == 0 && SQLSTATE_DEADLOCK.equals(e.getSQLState())) {
                    continue;
                }
                PluginLog.error(logger, storageName() + " upsertUsername", e);
                return false;
            }
        }
        return false;
    }

    @Override
    public int importSnapshot(StorageSnapshot snapshot) {
        if (snapshot == null || snapshot.players().isEmpty()) return 0;
        int imported = 0;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement clearStaleName = conn.prepareStatement(
                    "UPDATE " + tables.player() + " SET username = NULL WHERE username = ? AND uuid <> ?");
                 PreparedStatement upsertPlayer = conn.prepareStatement(
                         "INSERT INTO " + tables.player() + " (uuid, username) VALUES (?, ?) " +
                                 "ON DUPLICATE KEY UPDATE username = COALESCE(VALUES(username), username)");
                 PreparedStatement upsertScale = conn.prepareStatement(
                         "INSERT INTO " + tables.scales() + " (player_id, scale, valid) " +
                                 "SELECT id, ?, TRUE FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE scale = VALUES(scale), valid = TRUE");
                 PreparedStatement upsertGender = conn.prepareStatement(
                         "INSERT INTO " + tables.genders() + " (player_id, gender_key, valid) " +
                                 "SELECT id, ?, TRUE FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE gender_key = VALUES(gender_key), valid = TRUE");
                 PreparedStatement upsertGrowthTime = conn.prepareStatement(
                         "INSERT INTO " + tables.growthTime() + " (player_id, growth_seconds, valid) " +
                                 "SELECT id, ?, TRUE FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE growth_seconds = VALUES(growth_seconds), valid = TRUE");
                 PreparedStatement upsertPlaytime = conn.prepareStatement(
                         "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                                 "SELECT id, ?, ?, ?, ?, ? FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE " +
                                 "first_seen = LEAST(first_seen, VALUES(first_seen)), " +
                                 "last_seen = GREATEST(last_seen, VALUES(last_seen)), " +
                                 "total_seconds = GREATEST(total_seconds, VALUES(total_seconds)), " +
                                 "sessions = GREATEST(sessions, VALUES(sessions))")) {
                int chunk = 0;
                for (StorageSnapshot.PlayerRecord rec : snapshot.players()) {
                    if (rec == null || rec.uuid() == null) continue;
                    String uuidStr = rec.uuid().toString();
                    String name = sanitizeUsername(rec.username());

                    if (name != null) {
                        clearStaleName.setString(1, name);
                        clearStaleName.setString(2, uuidStr);
                        clearStaleName.executeUpdate();
                    }

                    upsertPlayer.setString(1, uuidStr);
                    upsertPlayer.setString(2, name);
                    upsertPlayer.executeUpdate();

                    if (rec.customScale() != null && Double.isFinite(rec.customScale())) {
                        upsertScale.setDouble(1, rec.customScale());
                        upsertScale.setString(2, uuidStr);
                        upsertScale.executeUpdate();
                    }

                    String gender = sanitizeGenderKey(rec.genderKey());
                    if (gender != null) {
                        upsertGender.setString(1, gender);
                        upsertGender.setString(2, uuidStr);
                        upsertGender.executeUpdate();
                    }

                    if (rec.growthSeconds() != null) {
                        upsertGrowthTime.setLong(1, rec.growthSeconds());
                        upsertGrowthTime.setString(2, uuidStr);
                        upsertGrowthTime.executeUpdate();
                    }

                    for (Map.Entry<String, PlayTime> ptEntry : rec.playtimes().entrySet()) {
                        PlayTime pt = ptEntry.getValue();
                        if (pt == null) continue;
                        upsertPlaytime.setString(1, sanitizeServer(ptEntry.getKey()));
                        upsertPlaytime.setLong(2, pt.first());
                        upsertPlaytime.setLong(3, pt.last());
                        upsertPlaytime.setLong(4, pt.total());
                        upsertPlaytime.setInt(5, pt.sessions());
                        upsertPlaytime.setString(6, uuidStr);
                        upsertPlaytime.executeUpdate();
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
                PluginLog.error(logger, storageName() + " importSnapshot", e);
                return -1;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " importSnapshot", e);
            return -1;
        }
        return imported;
    }
}
