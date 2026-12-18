package org.misqzy.flectonegrowth.common.storage;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.storage.migration.LegacyTableMigration;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaVersionStore;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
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
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Shared JDBC/HikariCP plumbing for the MySQL and MariaDB backends.
 */
public abstract class AbstractSqlStorage implements Storage {

    private static final int MAX_USERNAME_LENGTH = 32;
    private static final int INIT_LOCK_TIMEOUT_SECONDS = 30;
    private static final Pattern SAFE_HOST_PATTERN = Pattern.compile(
            "^(?:[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?(?:\\.[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?)*|\\[[0-9A-Fa-f:.]+\\])$");
    private static final Set<String> BLOCKED_JDBC_PARAMS = Set.of(
            "autodeserialize",
            "queryinterceptors",
            "statementinterceptors",
            "allowloadlocalinfile",
            "allowlocalinfile",
            "allowloadlocalinfileinpath",
            "allowurlinlocalinfile",
            "allowmultiqueries",
            "initsql",
            "detectcustomcollations",
            "socketfactory",
            "exceptioninterceptors",
            "connectionlifecycleinterceptors",
            "logger",
            "authenticationplugins",
            "sessionvariables",
            "clientcertificatekeystoreurl",
            "trustcertificatekeystoreurl",
            "loadbalanceconnectiongroup"
    );

    protected final Logger logger;
    protected volatile HikariDataSource dataSource;

    private final SqlConnectionSettings settings;
    private final String pluginVersion;
    private final TableNames tables;
    private final String upsertSchemaVersionSql;
    private final JdbcDriverProvider driverProvider;

    protected AbstractSqlStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion) {
        this(logger, settings, pluginVersion, JdbcDriverProvider.CLASSPATH);
    }

    protected AbstractSqlStorage(Logger logger, SqlConnectionSettings settings, String pluginVersion,
                                 JdbcDriverProvider driverProvider) {
        this.logger = logger;
        this.settings = settings;
        this.pluginVersion = pluginVersion;
        this.tables = new TableNames(settings.tablePrefix());
        this.upsertSchemaVersionSql = "INSERT INTO " + tables.schemaVersion() + " (id, version) VALUES (1, ?) "
                + "ON DUPLICATE KEY UPDATE version = VALUES(version)";
        this.driverProvider = Objects.requireNonNull(driverProvider, "driverProvider");
    }

    protected abstract String buildJdbcUrl(SqlConnectionSettings settings);
    protected abstract String storageName();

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
        String params = rawParams.isEmpty() ? defaultParams : validateParams(rawParams);
        return schemePrefix + host + ":" + port + "/" + database + "?" + params;
    }

    private static String validateParams(String params) {
        if (containsAny(params, '\r', '\n', '#')) {
            throw new IllegalArgumentException("Disallowed control character in storage.database.params");
        }
        for (String pair : params.split("&")) {
            if (pair.isEmpty()) continue;
            int eq = pair.indexOf('=');
            String rawKey = (eq < 0 ? pair : pair.substring(0, eq)).trim();
            if (rawKey.indexOf('%') >= 0) {
                throw new IllegalArgumentException("Percent-encoded JDBC parameter keys are disallowed: '" + rawKey + "'");
            }
            String decodedKey;
            try {
                decodedKey = URLDecoder.decode(rawKey, StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException("Malformed JDBC parameter key: '" + rawKey + "'", e);
            }
            if (BLOCKED_JDBC_PARAMS.contains(decodedKey)) {
                throw new IllegalArgumentException("Disallowed JDBC parameter in storage.database.params: '" + decodedKey + "'");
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

    private Connection openConnection() throws SQLException {
        HikariDataSource ds = this.dataSource;
        if (ds == null || ds.isClosed()) {
            throw new SQLException(storageName() + " storage is closed");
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
                LegacyTableMigration.renameIfNeeded(conn, logger, storageName(), tables.prefix());
                if (tableExists(conn, tables.schemaVersion())) {
                    // Existing installation: run pending migrations BEFORE createTables() so
                    // fresh 0.6.0 tables don't collide with older migration steps (e.g. 0.2.1/0.2.7/0.2.11).
                    SchemaVersionStore.migrateIfNeeded(conn, type(), tables, upsertSchemaVersionSql, pluginVersion, logger, storageName());
                    createTables(conn);
                } else {
                    // Brand-new installation: create tables directly in the current shape, then stamp version.
                    createTables(conn);
                    SchemaVersionStore.migrateIfNeeded(conn, type(), tables, upsertSchemaVersionSql, pluginVersion, logger, storageName());
                }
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

    private static boolean tableExists(Connection conn, String tableName) throws SQLException {
        DatabaseMetaData meta = conn.getMetaData();
        String escape = meta.getSearchStringEscape();
        String escaped = escape == null || escape.isEmpty() ? tableName
                : tableName.replace("_", escape + "_").replace("%", escape + "%");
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
            PluginLog.warn(logger, storageName() + " connection test", e);
            return false;
        }
    }

    @Override
    public void close() {
        closeAndClear();
    }

    private static final String TABLE_SUFFIX = ") ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_unicode_ci";

    private void createTables(Connection conn) throws SQLException {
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

        executeUpdate(conn,
                "CREATE TABLE IF NOT EXISTS " + tables.schemaVersion() + " (" +
                        "id INT PRIMARY KEY, version VARCHAR(32) NOT NULL" + TABLE_SUFFIX);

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

    private static void executeUpdate(Connection conn, String sql) throws SQLException {
        try (var statement = conn.prepareStatement(sql)) {
            statement.executeUpdate();
        }
    }

    @Override
    public StoredPlayerData loadStoredData(UUID uuid, String server) {
        return SqlOps.loadStoredData(dataSource, tables, uuid, server, logger, storageName());
    }

    @Override
    public Double getCustomScale(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT s.scale FROM " + tables.scales() + " s JOIN " + tables.player() + " p ON s.player_id = p.id " +
                        "WHERE p.uuid = ? AND s.valid = 1",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getDouble("scale"), null,
                logger, storageName(), "getCustomScale");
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
    public boolean removeCustomScale(UUID uuid) {
        return SqlOps.update(dataSource,
                "UPDATE " + tables.scales() + " SET valid = 0 " +
                        "WHERE player_id = (SELECT id FROM " + tables.player() + " WHERE uuid = ?) AND valid = 1",
                stmt -> stmt.setString(1, uuid.toString()),
                logger, storageName(), "removeCustomScale");
    }

    @Override
    public String getGenderKey(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT g.gender_key FROM " + tables.genders() + " g JOIN " + tables.player() + " p ON g.player_id = p.id " +
                        "WHERE p.uuid = ? AND g.valid = 1",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getString("gender_key"), null,
                logger, storageName(), "getGenderKey");
    }

    @Override
    public boolean setGenderKey(UUID uuid, String genderKey) {
        if (genderKey == null || genderKey.isBlank()) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.genders() + " (player_id, gender_key, valid) " +
                            "SELECT id, ?, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE gender_key = VALUES(gender_key), valid = 1")) {
                stmt.setString(1, genderKey.toLowerCase(Locale.ROOT));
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
    public Long getGrowthTimeSeconds(UUID uuid) {
        return SqlOps.query(dataSource,
                "SELECT t.growth_seconds FROM " + tables.growthTime() + " t JOIN " + tables.player() + " p ON t.player_id = p.id " +
                        "WHERE p.uuid = ? AND t.valid = 1",
                stmt -> stmt.setString(1, uuid.toString()),
                rs -> rs.getLong("growth_seconds"), null,
                logger, storageName(), "getGrowthTimeSeconds");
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
                logger, storageName(), "getPlayTime");
    }

    @Override
    public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) {
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                            "SELECT id, ?, ?, ?, 0, 1 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), sessions = sessions + 1")) {
                stmt.setString(1, server);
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
                logger, storageName(), "checkpointPlayTime");
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        try (Connection conn = openConnection()) {
            ensurePlayerRow(conn, uuid);
            try (PreparedStatement stmt = conn.prepareStatement(
                    "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                            "SELECT id, ?, ?, ?, ?, 0 FROM " + tables.player() + " WHERE uuid = ? " +
                            "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), total_seconds = total_seconds + VALUES(total_seconds)")) {
                stmt.setString(1, server);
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
    public int addPlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid,
                                String server, long nowEpochSeconds) {
        if (secondsByUuid.isEmpty()) return 0;
        int committed = 0;
        try (Connection conn = openConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try (PreparedStatement insertPlayer = conn.prepareStatement(
                    "INSERT INTO " + tables.player() + " (uuid, username) VALUES (?, ?) " +
                            "ON DUPLICATE KEY UPDATE username = COALESCE(username, VALUES(username))");
                 PreparedStatement addPt = conn.prepareStatement(
                         "INSERT INTO " + tables.playtime() + " (player_id, server, first_seen, last_seen, total_seconds, sessions) " +
                                 "SELECT id, ?, ?, ?, ?, 0 FROM " + tables.player() + " WHERE uuid = ? " +
                                 "ON DUPLICATE KEY UPDATE last_seen = GREATEST(last_seen, VALUES(last_seen)), total_seconds = total_seconds + VALUES(total_seconds)")) {
                int batchCount = 0;
                for (Map.Entry<UUID, Long> entry : secondsByUuid.entrySet()) {
                    long sec = entry.getValue();
                    if (sec <= 0) continue;
                    UUID uuid = entry.getKey();
                    String uuidStr = uuid.toString();
                    String name = sanitizeUsername(namesByUuid != null ? namesByUuid.get(uuid) : null);

                    insertPlayer.setString(1, uuidStr);
                    insertPlayer.setString(2, name);
                    insertPlayer.addBatch();

                    addPt.setString(1, server);
                    addPt.setLong(2, nowEpochSeconds);
                    addPt.setLong(3, nowEpochSeconds);
                    addPt.setLong(4, sec);
                    addPt.setString(5, uuidStr);
                    addPt.addBatch();

                    batchCount++;
                    if (batchCount >= 250) {
                        insertPlayer.executeBatch();
                        addPt.executeBatch();
                        conn.commit();
                        committed += batchCount;
                        batchCount = 0;
                    }
                }
                if (batchCount > 0) {
                    insertPlayer.executeBatch();
                    addPt.executeBatch();
                    conn.commit();
                    committed += batchCount;
                }
            } catch (SQLException e) {
                try { conn.rollback(); } catch (SQLException rb) { e.addSuppressed(rb); }
                PluginLog.error(logger, storageName() + " addPlayTimeBatch", e);
                return committed;
            } finally {
                try { conn.setAutoCommit(originalAutoCommit); } catch (SQLException ignored) {}
            }
        } catch (SQLException e) {
            PluginLog.error(logger, storageName() + " addPlayTimeBatch", e);
            return committed;
        }
        return committed;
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
                try (PreparedStatement upsert = conn.prepareStatement(
                        "INSERT INTO " + tables.player() + " (uuid, username) VALUES (?, ?) " +
                                "ON DUPLICATE KEY UPDATE username = VALUES(username)")) {
                    upsert.setString(1, uuid.toString());
                    upsert.setString(2, safeName);
                    upsert.executeUpdate();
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
            PluginLog.error(logger, storageName() + " upsertUsername", e);
            return false;
        }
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

    private UUID parseUuidOrNull(String raw) {
        if (raw == null) return null;
        try {
            return UUID.fromString(raw);
        } catch (IllegalArgumentException e) {
            PluginLog.warn(logger, storageName() + " malformed UUID '" + raw + "'", e);
            return null;
        }
    }

    private static String sanitizeUsername(String username) {
        if (username == null || username.isBlank()) return null;
        return username.length() <= MAX_USERNAME_LENGTH ? username : username.substring(0, MAX_USERNAME_LENGTH);
    }
}
