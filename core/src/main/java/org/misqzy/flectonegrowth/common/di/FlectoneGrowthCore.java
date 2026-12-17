package org.misqzy.flectonegrowth.common.di;

import com.google.inject.AbstractModule;
import com.google.inject.Guice;
import com.google.inject.Injector;
import com.google.inject.Module;
import lombok.Getter;
import lombok.experimental.Accessors;
import org.misqzy.flectonegrowth.common.platform.PlayerLookup;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.config.ConfigBundle;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.config.IntegrationsConfig;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.lang.Messages;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;
import org.misqzy.flectonegrowth.common.storage.Storage;
import org.misqzy.flectonegrowth.common.storage.StorageFactory;
import org.misqzy.flectonegrowth.common.storage.StorageType;

import java.util.logging.Logger;

/**
 * Entry point every platform module boots through. Mirrors the role
 * FlectonePulse's per-platform {@code *Bootstrap} classes play: build the
 * platform-specific Guice module (Platform/Scheduler/NetworkMessenger/
 * PlayerLookup bindings), hand it here together with the loaded config, and
 * get back a ready {@link GrowthEngine}.
 */
public final class FlectoneGrowthCore {

    private record CoreState(
            CoreConfig config,
            IntegrationsConfig integrations,
            Storage storage,
            GenderRegistry genderRegistry,
            Messages messages
    ) {}

    private final Platform platform;
    @Getter
    @Accessors(fluent = true)
    private Injector injector;
    /** Single atomic snapshot of all reloadable state so readers never observe torn config/storage/messages combinations. */
    private volatile CoreState state;
    private volatile boolean closed;

    // Guards reload() and shutdown() against overlapping invocations.
    private final Object reloadLock = new Object();

    private FlectoneGrowthCore(Platform platform) {
        this.platform = platform;
    }

    public CoreConfig config() { return state.config(); }
    public IntegrationsConfig integrations() { return state.integrations(); }
    public Storage storage() { return state.storage(); }
    public GenderRegistry genderRegistry() { return state.genderRegistry(); }
    public Messages messages() { return state.messages(); }

    /**
     * @param platform       platform-supplied handle (data folder, logger, scheduler, server id)
     * @param platformModule binds {@link Scheduler}, {@link NetworkMessenger} and {@link PlayerLookup}
     * @param resources      every parsed config resource - see {@link ConfigBundle}
     */
    public static FlectoneGrowthCore bootstrap(Platform platform, Module platformModule, ConfigBundle resources) {
        FlectoneGrowthCore core = new FlectoneGrowthCore(platform);
        core.buildAll(platformModule, resources);
        return core;
    }

    private void buildAll(Module platformModule, ConfigBundle resources) {
        CoreConfig initialConfig = new CoreConfig(resources.mainConfig());
        IntegrationsConfig initialIntegrations = new IntegrationsConfig(resources.integrationsConfig());
        GenderRegistry initialGenderRegistry = new GenderRegistry(resources.genderConfig(), initialConfig.maxScale());
        Messages initialMessages = new Messages(resources.messagesByLocale(), initialConfig.locale(),
                initialConfig.primaryColor(), initialConfig.secondaryColor(), resources.fcolors());
        Storage initialStorage = initStorage(platform.logger(), platform.dataFolder(), initialConfig);
        this.state = new CoreState(initialConfig, initialIntegrations, initialStorage, initialGenderRegistry, initialMessages);

        this.injector = Guice.createInjector(
                new CoreModule(this::config, this::storage, this::genderRegistry),
                platformModule,
                new AbstractModule() {
                    @Override
                    protected void configure() {
                        bind(Platform.class).toInstance(platform);
                    }
                }
        );
    }

    /** Falls back to YAML storage if the configured backend fails to initialise (e.g. bad DB credentials or invalid table-prefix). */
    private static Storage initStorage(Logger logger, java.io.File dataFolder, CoreConfig config) {
        try {
            Storage primary = StorageFactory.create(logger, dataFolder, config);
            if (primary.initialize()) {
                if (!primary.testConnection()) {
                    logger.fine("Storage connection test failed after initialisation.");
                }
                return primary;
            }
        } catch (RuntimeException e) {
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

    /**
     * Rebuilds config/storage/gender registry from freshly re-read files and hot-swaps them into the
     * running engine.
     */
    public void reload(ConfigBundle resources) {
        synchronized (reloadLock) {
            if (closed) return;

            CoreState current = this.state;
            CoreConfig oldConfig = current.config();
            Storage oldStorage = current.storage();

            // Build all pure-memory configs BEFORE opening a new storage pool so a failure
            // in gender/integrations/messages can never leak an opened HikariDataSource.
            CoreConfig newConfig = new CoreConfig(resources.mainConfig());
            IntegrationsConfig newIntegrations = new IntegrationsConfig(resources.integrationsConfig());
            GenderRegistry newGenderRegistry = new GenderRegistry(resources.genderConfig(), newConfig.maxScale());
            Messages newMessages = new Messages(resources.messagesByLocale(), newConfig.locale(),
                    newConfig.primaryColor(), newConfig.secondaryColor(), resources.fcolors());

            Storage newStorage = oldStorage;
            boolean storageChanged = storageChanged(oldConfig, oldStorage, newConfig);
            if (storageChanged) {
                newStorage = initStorage(platform.logger(), platform.dataFolder(), newConfig);
            }

            try {
                if (oldConfig.networkSyncEnabled() != newConfig.networkSyncEnabled()) {
                    platform.logger().warning("network.sync-enabled changed (" + oldConfig.networkSyncEnabled() + " -> "
                            + newConfig.networkSyncEnabled() + "); restart the server for it to take effect.");
                }

                this.state = new CoreState(newConfig, newIntegrations, newStorage, newGenderRegistry, newMessages);
                growthEngine().applyReload(newConfig, newStorage, newGenderRegistry);
            } catch (RuntimeException e) {
                if (storageChanged && newStorage != oldStorage) {
                    newStorage.close();
                }
                this.state = current;
                throw e;
            }

            if (storageChanged && oldStorage != newStorage) {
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

    /** Whether any DB connection detail {@link #reload} would otherwise silently keep using has changed. */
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
            if (injector != null) {
                try {
                    growthEngine().flushAllOnlinePlaytimes();
                } catch (RuntimeException e) {
                    platform.logger().warning("Failed to flush online playtimes during shutdown: " + e.getMessage());
                }
            }
            CoreState current = this.state;
            if (current != null && current.storage() != null) {
                current.storage().close();
            }
        }
    }

    public GrowthEngine growthEngine() {
        return injector.getInstance(GrowthEngine.class);
    }

    public String genderDisplayName(Gender gender) {
        CoreState s = this.state;
        return s.genderRegistry().resolveDisplayName(gender, s.messages()::rawOrNull);
    }

    /** {@code player}'s *current* gender's display name - see {@link #genderDisplayName(Gender)}. */
    public String genderDisplayName(PlatformPlayer player) {
        return genderDisplayName(growthEngine().genderOf(player));
    }

    /** {@code gender}'s configured display name in {@code locale} (or config.yml's default when {@code locale} is {@code null}/not loaded) - see {@link #genderDisplayName(Gender)}. */
    public String genderDisplayName(Gender gender, String locale) {
        CoreState s = this.state;
        return s.genderRegistry().resolveDisplayName(gender, key -> s.messages().rawOrNull(locale, key));
    }

    /** {@code player}'s *current* gender's display name in {@code locale} - see {@link #genderDisplayName(Gender, String)}. */
    public String genderDisplayName(PlatformPlayer player, String locale) {
        return genderDisplayName(growthEngine().genderOf(player), locale);
    }
}
