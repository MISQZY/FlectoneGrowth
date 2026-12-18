package org.misqzy.flectonegrowth.common.config;

import lombok.Getter;
import lombok.experimental.Accessors;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.storage.StorageType;

import java.util.Locale;
import java.util.logging.Logger;

/**
 * Immutable snapshot of everything the growth engine needs from config.yml.
 * A fresh instance is built on every reload; nothing here mutates in place,
 * which removes the "half old / half new config" hazard the original
 * {@code PluginConfig} had when individual fields were re-assigned.
 *
 * <p>The constructor's config-parsing logic (defaults, the derived
 * {@code storageType} fallback) is hand-written and stays that way - only
 * the getters below are Lombok-generated ({@link Getter} + fluent
 * {@link Accessors}, matching every field's existing bare-name accessor).</p>
 */
@Getter
@Accessors(fluent = true)
public final class CoreConfig {

    /** The plugin build that generated this config.yml - kept in sync on every startup by ConfigMigrator, so this is always the currently-running build's version, not a stale snapshot. */
    private final String version;
    private final double minScale;
    private final double maxScale;
    private final String locale;
    private final String primaryColor;
    private final String secondaryColor;

    private final long growTimeSeconds;
    private final long growTimeMinSeconds;
    private final long growTimeMaxSeconds;
    private final boolean autoGrowth;
    private final double growthUpdateIntervalSeconds;
    private final boolean pauseWhenBoxedIn;

    private final StorageType storageType;
    private final String dbHost;
    private final int dbPort;
    private final String dbName;
    private final String dbUsername;
    private final String dbPassword;
    private final String dbTablePrefix;
    private final String dbParams;
    private final int maxPoolSize;
    private final int minIdle;
    private final long connectionTimeoutMs;
    private final long idleTimeoutMs;
    private final long maxLifetimeMs;

    private final boolean networkSyncEnabled;
    /** Whether playtime is tracked in a bucket scoped to this running server (keyed by its own {@code server} id) rather than one shared network-wide total. Only consulted when {@link #networkSyncEnabled()} is on. */
    private final boolean networkPerServer;
    /** Whether time spent on this running server counts towards growth playtime at all - false for a hub/lobby server players idle on between real servers. A per-server setting (this server's own choice), not a network-wide list. Only consulted when {@link #networkSyncEnabled()} is on. */
    private final boolean networkIncludeServer;

    private final boolean updateCheckerEnabled;

    private static final Logger CONFIG_LOGGER = Logger.getLogger("FlectoneGrowth");

    public CoreConfig(ConfigView cfg) {
        this(cfg, null);
    }

    /** Creates a config snapshot optionally pinning {@code network.sync-enabled} to a boot-time value across reloads. */
    public CoreConfig(ConfigView cfg, Boolean pinnedNetworkSyncEnabled) {
        this.version = cfg.getString("version", "0.0.0").trim();
        double parsedMin = clampScale(cfg.getDouble("scale.min", 0.3), 0.3);
        double parsedMax = clampScale(cfg.getDouble("scale.max", 1.0), 1.0);
        if (parsedMin > parsedMax) {
            CONFIG_LOGGER.warning("scale.min (" + parsedMin + ") exceeds scale.max (" + parsedMax + ") in config.yml; swapping values.");
            this.minScale = parsedMax;
            this.maxScale = parsedMin;
        } else {
            this.minScale = parsedMin;
            this.maxScale = parsedMax;
        }
        String rawLocale = cfg.getString("locale", "en").trim().toLowerCase(Locale.ROOT);
        this.locale = rawLocale.isEmpty() ? "en" : rawLocale;
        this.primaryColor = cfg.getString("colors.primary", "gold");
        this.secondaryColor = cfg.getString("colors.secondary", "yellow");

        this.growTimeSeconds = minutesToSeconds(cfg.getLong("growth.time-minutes", 2880L));
        this.growTimeMinSeconds = minutesToSeconds(cfg.getLong("growth.time-min-minutes", 0L));
        this.growTimeMaxSeconds = minutesToSeconds(cfg.getLong("growth.time-max-minutes", 0L));
        this.autoGrowth = cfg.getBoolean("growth.auto-growth", true);
        this.growthUpdateIntervalSeconds = sanitizePositive(cfg.getDouble("growth.update-interval-seconds", 5.0), 5.0);
        this.pauseWhenBoxedIn = cfg.getBoolean("growth.pause-when-boxed-in", true);

        String rawStorageType = cfg.getString("storage.type", "H2").trim();
        StorageType parsedType;
        try {
            parsedType = StorageType.valueOf(rawStorageType.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            CONFIG_LOGGER.warning("Unknown storage.type '" + rawStorageType + "' in config.yml; falling back to H2.");
            parsedType = StorageType.H2;
        }
        this.storageType = parsedType;

        this.dbHost = cfg.getString("storage.database.host", "localhost");
        this.dbPort = cfg.getInt("storage.database.port", 3306);
        // Deliberately still "playergrowth", not "flectonegrowth": this is the
        // MySQL/MariaDB database name an existing install's config.yml relies
        // on by omission (no explicit storage.database.name set). Changing
        // the default would point every upgrading shared-DB install at a
        // different, empty database instead of the one it's always used -
        // unlike the table names below (renamed via LegacyTableMigration),
        // there's no safe way to rename a database out from under a JDBC
        // user that may not even hold the privilege to do so.
        this.dbName = cfg.getString("storage.database.name", "playergrowth");
        this.dbUsername = cfg.getString("storage.database.username", "root");
        this.dbPassword = cfg.getString("storage.database.password", "");
        // Lets a network sharing one physical database run several
        // FlectoneGrowth instances (or coexist with a renamed legacy
        // install) side by side without their tables colliding - default
        // matches every table name this project has always used, so an
        // unset key changes nothing for an existing install. No trailing
        // '_' needed here - TableNames appends it automatically.
        this.dbTablePrefix = cfg.getString("storage.database.table-prefix", "flectonegrowth");
        // Raw JDBC URL query string appended after '?' (e.g.
        // "useSSL=true&characterEncoding=utf8") - blank (the default) keeps
        // using this project's own built-in defaults, see MySQLStorage/
        // MariaDbStorage#buildJdbcUrl. Only consulted for MYSQL/MARIADB.
        this.dbParams = cfg.getString("storage.database.params", "");
        this.maxPoolSize = cfg.getInt("storage.database.pool.maximum-pool-size", 10);
        this.minIdle = cfg.getInt("storage.database.pool.minimum-idle", 2);
        this.connectionTimeoutMs = cfg.getLong("storage.database.pool.connection-timeout", 30_000L);
        this.idleTimeoutMs = cfg.getLong("storage.database.pool.idle-timeout", 600_000L);
        this.maxLifetimeMs = cfg.getLong("storage.database.pool.max-lifetime", 1_800_000L);

        boolean configuredSync = cfg.getBoolean("network.sync-enabled", false);
        this.networkSyncEnabled = pinnedNetworkSyncEnabled != null ? pinnedNetworkSyncEnabled : configuredSync;
        this.networkPerServer = cfg.getBoolean("network.per-server", false);
        this.networkIncludeServer = cfg.getBoolean("network.include-server", true);

        this.updateCheckerEnabled = cfg.getBoolean("update-checker.enabled", true);
    }

    public boolean isRangeMode() {
        return growTimeMinSeconds > 0 && growTimeMaxSeconds > growTimeMinSeconds;
    }

    private static double sanitizePositive(double value, double fallback) {
        return Double.isFinite(value) && value > 0.0 ? value : fallback;
    }

    private static double clampScale(double value, double fallback) {
        double positive = sanitizePositive(value, fallback);
        return Math.max(GenderRegistry.MIN_VALID_SCALE, Math.min(GenderRegistry.MAX_VALID_SCALE, positive));
    }

    private static long minutesToSeconds(long minutes) {
        if (minutes <= 0L) return 0L;
        return Math.min(minutes, Long.MAX_VALUE / 60L) * 60L;
    }

    // network.server is deliberately not parsed here: the actual identifier
    // (Platform#serverId()) needs to auto-generate and persist a UUID back
    // to config.yml the first time it's blank, which this immutable,
    // rebuilt-on-every-reload snapshot has no business doing. The platform
    // module resolves and owns it once, at bootstrap - see each platform's
    // FlectoneGrowthPlugin#bootstrapCore() and ServerIdProvisioner.
}
