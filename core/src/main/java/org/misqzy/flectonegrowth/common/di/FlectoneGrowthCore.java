package org.misqzy.flectonegrowth.common.di;

import org.misqzy.flectonegrowth.common.config.ConfigBundle;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.config.IntegrationsConfig;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.lang.Messages;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.PlayerLookup;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;
import org.misqzy.flectonegrowth.common.storage.Storage;
import org.misqzy.flectonegrowth.common.storage.StorageFactory;

import java.time.Duration;
import java.util.logging.Logger;

/**
 * Entry point every platform module boots through. Directly wires core's
 * collaborators ({@link GrowthEngine}, {@link ProfileCache}, {@link UsernameCache})
 * without a reflection-based DI container, keeping startup fast and the
 * distributable JAR lean.
 */
public final class FlectoneGrowthCore {

    private record CoreState(
            CoreConfig config,
            IntegrationsConfig integrations,
            Storage storage,
            GenderRegistry genderRegistry,
            Messages messages
    ) {}

    private static final Duration DRAIN_TIMEOUT = Duration.ofSeconds(5);

    private final Platform platform;
    private final GrowthEngine growthEngine;
    /** Single atomic snapshot of all reloadable state so readers never observe torn config/storage/messages combinations. */
    private volatile CoreState state;
    private volatile boolean closed;

    // Guards reload() and shutdown() against overlapping invocations.
    private final Object reloadLock = new Object();

    private FlectoneGrowthCore(Platform platform, NetworkMessenger messenger,
                               PlayerLookup playerLookup, ConfigBundle resources) {
        this.platform = platform;
        CoreConfig initialConfig = new CoreConfig(resources.mainConfig());
        IntegrationsConfig initialIntegrations = new IntegrationsConfig(resources.integrationsConfig());
        GenderRegistry initialGenderRegistry = new GenderRegistry(resources.genderConfig(), initialConfig.maxScale());
        Messages initialMessages = new Messages(resources.messagesByLocale(), initialConfig.locale(),
                initialConfig.primaryColor(), initialConfig.secondaryColor(), resources.fcolors());
        Storage initialStorage = initStorage(platform, initialConfig);
        this.state = new CoreState(initialConfig, initialIntegrations, initialStorage, initialGenderRegistry, initialMessages);

        this.growthEngine = new GrowthEngine(
                platform,
                new ProfileCache(),
                new UsernameCache(),
                messenger,
                playerLookup,
                initialConfig,
                initialStorage,
                initialGenderRegistry
        );
    }

    public CoreConfig config() { return state.config(); }
    public IntegrationsConfig integrations() { return state.integrations(); }
    public Storage storage() { return state.storage(); }
    public GenderRegistry genderRegistry() { return state.genderRegistry(); }
    public Messages messages() { return state.messages(); }
    public Platform platform() { return platform; }
    public Scheduler scheduler() { return platform.scheduler(); }
    public GrowthEngine growthEngine() { return growthEngine; }

    /**
     * @param platform     platform-supplied handle (data folder, logger, scheduler, server id)
     * @param messenger    cross-server sync transport (or {@link NetworkMessenger#DISABLED})
     * @param playerLookup online-player lookup by UUID
     * @param resources    every parsed config resource - see {@link ConfigBundle}
     */
    public static FlectoneGrowthCore bootstrap(Platform platform, NetworkMessenger messenger,
                                               PlayerLookup playerLookup, ConfigBundle resources) {
        return new FlectoneGrowthCore(platform, messenger, playerLookup, resources);
    }

    /** Falls back to YAML storage if the configured backend fails to initialise (e.g. bad DB credentials or invalid table-prefix). */
    private static Storage initStorage(Platform platform, CoreConfig config) {
        Logger logger = platform.logger();
        java.io.File dataFolder = platform.dataFolder();
        try {
            Storage primary = StorageFactory.create(logger, dataFolder, config, platform.driverProvider());
            if (primary.initialize()) {
                if (!primary.testConnection()) {
                    logger.fine("Storage connection test failed after initialisation.");
                }
                return primary;
            }
        } catch (RuntimeException | LinkageError e) {
            logger.severe("Failed to construct " + config.storageType() + " storage: " + e.getMessage());
        }

        logger.severe(config.storageType() + " storage is unavailable, falling back to YAML (see the error above).");
        Storage fallback = StorageFactory.createFallback(logger, dataFolder);
        if (fallback.initialize()) {
            logger.fine("Using YAML storage as a fallback.");
            return fallback;
        }

        throw new IllegalStateException("All storage backends failed to initialise (configured + YAML fallback).");
    }

    /** Rebuilds config/storage/gender registry from freshly re-read files and hot-swaps them into the running engine. */
    public void reload(ConfigBundle resources) {
        synchronized (reloadLock) {
            if (closed) return;

            CoreState current = this.state;
            CoreConfig oldConfig = current.config();
            Storage oldStorage = current.storage();

            // Build all pure-memory configs BEFORE opening a new storage pool so a failure
            // in gender/integrations/messages can never leak an opened HikariDataSource.
            // Pin network.sync-enabled to its boot-time value (the plugin messaging channel is
            // registered once at bootstrap), matching the restart-required warning below.
            boolean configuredSync = resources.mainConfig().getBoolean("network.sync-enabled", false);
            CoreConfig newConfig = new CoreConfig(resources.mainConfig(), oldConfig.networkSyncEnabled());
            IntegrationsConfig newIntegrations = new IntegrationsConfig(resources.integrationsConfig());
            GenderRegistry newGenderRegistry = new GenderRegistry(resources.genderConfig(), newConfig.maxScale());
            Messages newMessages = new Messages(resources.messagesByLocale(), newConfig.locale(),
                    newConfig.primaryColor(), newConfig.secondaryColor(), resources.fcolors());

            Storage newStorage = oldStorage;
            boolean storageChanged = storageChanged(oldConfig, oldStorage, newConfig);
            boolean sessionBucketChanged = storageChanged
                    || oldConfig.networkIncludeServer() != newConfig.networkIncludeServer()
                    || oldConfig.networkPerServer() != newConfig.networkPerServer();

            if (sessionBucketChanged) {
                growthEngine.checkpointActiveSessions();
            }
            if (storageChanged) {
                newStorage = initStorage(platform, newConfig);
            }

            try {
                if (oldConfig.networkSyncEnabled() != configuredSync) {
                    platform.logger().warning("network.sync-enabled changed (" + oldConfig.networkSyncEnabled() + " -> "
                            + configuredSync + "); keeping " + oldConfig.networkSyncEnabled()
                            + " until the server restarts.");
                }

                this.state = new CoreState(newConfig, newIntegrations, newStorage, newGenderRegistry, newMessages);
                growthEngine.applyReload(newConfig, newStorage, newGenderRegistry);
            } catch (RuntimeException e) {
                if (storageChanged && newStorage != oldStorage) {
                    newStorage.close();
                }
                this.state = current;
                throw e;
            }

            if (storageChanged && oldStorage != newStorage) {
                growthEngine.drainPending(DRAIN_TIMEOUT);
                oldStorage.close();
            }
        }
    }

    private static boolean storageChanged(CoreConfig oldConfig, Storage oldStorage, CoreConfig newConfig) {
        if (oldStorage.type() != newConfig.storageType()) return true;
        return switch (newConfig.storageType()) {
            case YAML -> false;
            case H2 -> !oldConfig.dbTablePrefix().equals(newConfig.dbTablePrefix());
            case MYSQL, MARIADB -> connectionSettingsChanged(oldConfig, newConfig);
        };
    }

    private static boolean connectionSettingsChanged(CoreConfig oldConfig, CoreConfig newConfig) {
        return !oldConfig.dbHost().equals(newConfig.dbHost())
                || oldConfig.dbPort() != newConfig.dbPort()
                || !oldConfig.dbName().equals(newConfig.dbName())
                || !oldConfig.dbUsername().equals(newConfig.dbUsername())
                || !oldConfig.dbPassword().equals(newConfig.dbPassword())
                || !oldConfig.dbTablePrefix().equals(newConfig.dbTablePrefix())
                || !oldConfig.dbParams().equals(newConfig.dbParams())
                || oldConfig.maxPoolSize() != newConfig.maxPoolSize()
                || oldConfig.minIdle() != newConfig.minIdle()
                || oldConfig.connectionTimeoutMs() != newConfig.connectionTimeoutMs()
                || oldConfig.idleTimeoutMs() != newConfig.idleTimeoutMs()
                || oldConfig.maxLifetimeMs() != newConfig.maxLifetimeMs();
    }

    public void shutdown() {
        synchronized (reloadLock) {
            if (closed) return;
            closed = true;
            if (growthEngine != null) {
                try {
                    growthEngine.flushAllOnlinePlaytimes();
                } catch (RuntimeException e) {
                    platform.logger().warning("Failed to flush online playtimes during shutdown: " + e.getMessage());
                }
                // Wait for any already-queued unloadPlayer()/mutation tasks before closing storage
                // (during /stop, PlayerQuitEvent fires before onDisable()).
                growthEngine.drainPending(DRAIN_TIMEOUT);
            }
            CoreState current = this.state;
            if (current != null && current.storage() != null) {
                current.storage().close();
            }
        }
    }

    public String genderDisplayName(Gender gender) {
        CoreState s = this.state;
        return s.genderRegistry().resolveDisplayName(gender, s.messages()::rawOrNull);
    }

    /** {@code player}'s *current* gender's display name - see {@link #genderDisplayName(Gender)}. */
    public String genderDisplayName(PlatformPlayer player) {
        return genderDisplayName(growthEngine.genderOf(player));
    }

    /** {@code gender}'s configured display name in {@code locale} (or config.yml's default when {@code locale} is {@code null}/not loaded) - see {@link #genderDisplayName(Gender)}. */
    public String genderDisplayName(Gender gender, String locale) {
        CoreState s = this.state;
        return s.genderRegistry().resolveDisplayName(gender, key -> s.messages().rawOrNull(locale, key));
    }

    /** {@code player}'s *current* gender's display name in {@code locale} - see {@link #genderDisplayName(Gender, String)}. */
    public String genderDisplayName(PlatformPlayer player, String locale) {
        return genderDisplayName(growthEngine.genderOf(player), locale);
    }
}
