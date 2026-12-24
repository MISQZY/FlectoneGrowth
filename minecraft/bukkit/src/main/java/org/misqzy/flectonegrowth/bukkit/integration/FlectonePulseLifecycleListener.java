package org.misqzy.flectonegrowth.bukkit.integration;

import net.flectone.pulse.AddonInitializer;
import net.flectone.pulse.FlectonePulse;
import net.flectone.pulse.FlectonePulseAPI;
import net.flectone.pulse.annotation.Addon;
import net.flectone.pulse.annotation.Pulse;
import net.flectone.pulse.listener.PulseListener;
import net.flectone.pulse.model.event.Event;
import net.flectone.pulse.model.event.lifecycle.EnableEvent;
import net.flectone.pulse.model.event.lifecycle.ReloadEvent;
import net.flectone.pulse.platform.registry.AddonRegistry;
import net.flectone.pulse.platform.registry.ListenerRegistry;
import org.bukkit.Bukkit;
import org.bukkit.event.EventHandler;
import org.bukkit.event.HandlerList;
import org.bukkit.event.Listener;
import org.bukkit.event.server.PluginDisableEvent;
import org.bukkit.event.server.PluginEnableEvent;
import org.bukkit.plugin.java.JavaPlugin;
import org.misqzy.flectonegrowth.bukkit.BuildVersion;
import org.misqzy.flectonegrowth.common.config.ConfigView;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;

import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import java.util.logging.Logger;

/**
 * Integrates FlectoneGrowth's lifecycle with FlectonePulse so
 * {@link FlectonePulseHealthCheck}'s report stays fresh across FlectonePulse
 * startups and reloads:
 * <ul>
 *   <li>On <b>FlectonePulse 1.16.0+</b>, registers FlectoneGrowth as an external
 *   addon via {@link AddonRegistry#register(AddonInitializer)} (and cleanly
 *   unregisters it via {@link AddonRegistry#unregister(AddonInitializer)} on
 *   plugin disable or when {@code flectonepulse.enabled} is toggled off).
 *   FlectonePulse invokes {@link AddonInitializer#onDisable()} before each reload
 *   and {@link AddonInitializer#onEnable(FlectonePulse)} once configs and modules
 *   are ready again.</li>
 *   <li>On <b>older FlectonePulse (&lt; 1.16.0)</b>, where {@code AddonRegistry}
 *   does not exist, seamlessly falls back to permanent {@link PulseListener}
 *   registration via {@link ListenerRegistry#registerPermanent(PulseListener)}
 *   hooking {@code ReloadEvent} (END) and {@code EnableEvent} (READY).</li>
 * </ul>
 *
 * <p>This outer class is a Bukkit {@link Listener} and keeps every
 * {@code net.flectone.pulse.*} type out of its fields and method signatures so
 * it links cleanly when FlectonePulse is absent. The 1.16.0+ addon path
 * ({@link AddonBridge}/{@link FlectoneGrowthAddon}) and the legacy listener path
 * ({@link Pulses}) live in separate nested classes so a missing 1.16.0 class on
 * older FlectonePulse jars never prevents the legacy fallback from loading.</p>
 *
 * <p>Because FlectonePulse may enable after this plugin, or be enabled but not
 * ready yet, {@link #registerOnce} tries immediately, then again on Bukkit's
 * {@code PluginEnableEvent} for FlectonePulse, and polls briefly (once a second,
 * up to a minute) while FlectonePulse is present but not ready.</p>
 */
public final class FlectonePulseLifecycleListener implements Listener {

    /** How FlectoneGrowth is currently hooked into FlectonePulse's lifecycle. */
    public enum RegistrationMode {
        /** Not hooked (FlectonePulse absent, disabled in integrations.yml, or still starting). */
        NONE,
        /** Registered as a native external addon via FlectonePulse 1.16.0+'s {@code AddonRegistry}. */
        ADDON,
        /** Hooked via legacy {@code ListenerRegistry#registerPermanent} (FlectonePulse &lt; 1.16.0). */
        LEGACY
    }

    static final String ADDON_ID = "flectonegrowth";

    private static final long POLL_PERIOD_MILLIS = 1_000L;
    private static final int MAX_POLLS = 60;

    /** Set from this plugin's onDisable so callbacks (especially legacy permanent ones) go inert immediately. */
    private volatile boolean disabled;

    /** Current lifecycle hook mode, read by {@link FlectonePulseHealthCheck}. */
    private volatile RegistrationMode mode = RegistrationMode.NONE;

    /** Cached negative probe for the 1.16.0 Addon API; reset whenever FlectonePulse restarts. */
    private volatile boolean addonApiUnsupported;

    /** Registered {@link FlectoneGrowthAddon} handle (typed as {@code Object} to keep FlectonePulse types off this class). */
    private volatile Object registeredAddon;

    private final JavaPlugin plugin;
    private final Scheduler scheduler;
    private final Supplier<ConfigView> integrationsConfig;
    private final Supplier<String> activeServerId;
    private final AtomicBoolean registered = new AtomicBoolean();
    private volatile ScheduledTask pollTask;
    private int polls;

    private FlectonePulseLifecycleListener(JavaPlugin plugin, Scheduler scheduler,
                                           Supplier<ConfigView> integrationsConfig, Supplier<String> activeServerId) {
        this.plugin = plugin;
        this.scheduler = scheduler;
        this.integrationsConfig = integrationsConfig;
        this.activeServerId = activeServerId;
    }

    /**
     * Call exactly once from {@code onEnable()}, never from this plugin's own reload
     * path (use {@link #syncWithConfig()} on reload instead). {@code integrationsConfig}
     * is read lazily on every event so it reflects the current {@code integrations.yml} view.
     */
    public static FlectonePulseLifecycleListener registerOnce(
            JavaPlugin plugin,
            Scheduler scheduler,
            Supplier<ConfigView> integrationsConfig,
            Supplier<String> activeServerId) {
        FlectonePulseLifecycleListener listener = new FlectonePulseLifecycleListener(plugin, scheduler, integrationsConfig, activeServerId);
        Bukkit.getPluginManager().registerEvents(listener, plugin);
        if (listener.isIntegrationEnabled()
                && !listener.tryRegister(false)
                && FlectonePulseAccess.isPluginEnabled()) {
            listener.startPolling();
        }
        return listener;
    }

    /** Current registration mode for diagnostics ({@link FlectonePulseHealthCheck}). */
    public RegistrationMode mode() {
        return mode;
    }

    /**
     * Reconciles registration state with the current {@code integrations.yml} after
     * {@code /fg reload}. Must be called on the main/global server thread because
     * FlectonePulse's {@code AddonRegistry} is not thread-safe.
     */
    public void syncWithConfig() {
        if (disabled || !plugin.isEnabled()) return;
        if (!isIntegrationEnabled()) {
            cancelPolling();
            unregisterAddonIfPresent();
            FlectonePulseHealthCheck.resetSummary();
            return;
        }
        if (!registered.get() && FlectonePulseAccess.isPluginEnabled()) {
            if (!tryRegister(false)) startPolling();
        }
    }

    /**
     * Call from {@code onDisable()}: unregisters the Bukkit listener, cleanly
     * unregisters the 1.16.0+ addon if active, and renders any legacy permanent
     * {@code PulseListener} inert.
     */
    public void shutdown() {
        disabled = true;
        cancelPolling();
        unregisterAddonIfPresent();
        HandlerList.unregisterAll(this);
        FlectonePulseHealthCheck.resetSummary();
    }

    @EventHandler
    public void onPluginDisable(PluginDisableEvent event) {
        if (!FlectonePulseAccess.PLUGIN_NAME.equals(event.getPlugin().getName())) return;
        // FlectonePulse shutting down unregisters all addons and drops its registries: allow clean re-registration.
        registered.set(false);
        registeredAddon = null;
        mode = RegistrationMode.NONE;
        addonApiUnsupported = false;
        cancelPolling();
        FlectonePulseHealthCheck.resetSummary();
    }

    @EventHandler
    public void onPluginEnable(PluginEnableEvent event) {
        if (!FlectonePulseAccess.PLUGIN_NAME.equals(event.getPlugin().getName())) return;
        if (!isIntegrationEnabled()) return;
        if (!tryRegister(true)) startPolling();
    }

    private boolean isIntegrationEnabled() {
        ConfigView cfg = integrationsConfig.get();
        return cfg == null || cfg.getBoolean("flectonepulse.enabled", true);
    }

    /** @return {@code true} once registered (now or earlier). {@code reportOnSuccess}: re-run the health check, since startup was missed. */
    private boolean tryRegister(boolean reportOnSuccess) {
        if (registered.get()) return true;
        if (disabled || !plugin.isEnabled() || !isIntegrationEnabled() || !FlectonePulseAccess.isPluginEnabled()) {
            return false;
        }

        // Claim first so two triggers (enable event + poll) can't both register; roll back on NOT_READY.
        if (!registered.compareAndSet(false, true)) return true;

        if (!addonApiUnsupported) {
            try {
                AddonBridge.Attempt attempt = AddonBridge.register(this);
                switch (attempt.status()) {
                    case REGISTERED -> {
                        registeredAddon = attempt.handle();
                        mode = RegistrationMode.ADDON;
                        cancelPolling();
                        return true;
                    }
                    case NOT_READY -> {
                        registered.set(false);
                        return false;
                    }
                    case UNAVAILABLE -> addonApiUnsupported = true;
                }
            } catch (LinkageError e) {
                // FlectonePulse < 1.16.0: AddonRegistry / AddonInitializer absent; fall back to legacy PulseListener.
                addonApiUnsupported = true;
            } catch (RuntimeException e) {
                plugin.getLogger().warning("Could not register FlectoneGrowth as a FlectonePulse addon ("
                        + PluginLog.describe(e) + "); falling back to lifecycle listener.");
                addonApiUnsupported = true;
            }
        }

        try {
            if (!Pulses.register(this)) {
                registered.set(false);
                return false;
            }
            mode = RegistrationMode.LEGACY;
        } catch (RuntimeException | LinkageError e) {
            // Hard failure, not "not ready yet": stay claimed so it isn't retried until FlectonePulse restarts.
            plugin.getLogger().warning("Could not hook into FlectonePulse reload events ("
                    + PluginLog.describe(e)
                    + "); the integration status won't refresh after its reloads.");
            return true;
        }

        cancelPolling();
        if (reportOnSuccess) logSummaryLater();
        return true;
    }

    private void unregisterAddonIfPresent() {
        Object handle = registeredAddon;
        if (handle == null) return;
        registeredAddon = null;
        mode = RegistrationMode.NONE;
        registered.set(false);
        if (!FlectonePulseAccess.isPluginEnabled()) return;
        try {
            AddonBridge.unregister(handle);
        } catch (RuntimeException | LinkageError ignored) {
            // Best-effort cleanup during shutdown / disable
        }
    }

    private void startPolling() {
        if (registered.get() || pollTask != null || disabled || !plugin.isEnabled() || !isIntegrationEnabled()) return;
        polls = 0;
        pollTask = scheduler.runSyncTimer(() -> {
            if (disabled || !plugin.isEnabled() || !isIntegrationEnabled() || tryRegister(true)) {
                cancelPolling();
            } else if (++polls >= MAX_POLLS) {
                cancelPolling();
                plugin.getLogger().warning("FlectonePulse did not become ready within " + MAX_POLLS
                        + "s; its reloads won't refresh the integration status.");
            }
        }, POLL_PERIOD_MILLIS, POLL_PERIOD_MILLIS);
    }

    private void cancelPolling() {
        ScheduledTask task = pollTask;
        pollTask = null;
        if (task != null) task.cancel();
    }

    /** Deferred onto the global thread so FlectonePulse has finished flipping its ready flag after the event that triggered this. */
    private void logSummaryLater() {
        if (disabled || !plugin.isEnabled() || !isIntegrationEnabled()) return;
        scheduler.runSync(() -> {
            if (disabled || !plugin.isEnabled()) return;
            FlectonePulseHealthCheck.logSummary(plugin, integrationsConfig.get(), activeServerId.get(), mode);
        });
    }

    /** Called by {@link FlectoneGrowthAddon} after FlectonePulse re-enables addons at the end of a reload. */
    private void onAddonReloaded() {
        if (disabled || !plugin.isEnabled() || !isIntegrationEnabled()) return;
        plugin.getLogger().fine("FlectonePulse reloaded, re-checking integration status.");
        logSummaryLater();
    }

    /** Takes only JDK types: Bukkit reflects over every declared method of this class, so no FlectonePulse type may appear in any signature here. */
    private void onFlectonePulseReloaded(boolean successful, String failureMessage) {
        if (disabled || !plugin.isEnabled() || !isIntegrationEnabled()) return;
        Logger logger = plugin.getLogger();
        if (successful) {
            logger.fine("FlectonePulse reloaded, re-checking integration status.");
        } else {
            logger.warning("FlectonePulse reload failed, its previous state stays in effect: "
                    + (failureMessage != null ? failureMessage : "unknown error"));
        }
        // logSummary itself hops to the main thread if called from elsewhere.
        FlectonePulseHealthCheck.logSummary(plugin, integrationsConfig.get(), activeServerId.get(), mode);
    }

    /**
     * FlectonePulse 1.16.0+ external addon registration bridge. Isolated in its own
     * nested class so older FlectonePulse versions (&lt; 1.16.0) hit a caught
     * {@link LinkageError} here without affecting {@link Pulses}.
     */
    private static final class AddonBridge {
        enum Status { REGISTERED, NOT_READY, UNAVAILABLE }

        record Attempt(Status status, Object handle) {}

        private AddonBridge() {}

        static Attempt register(FlectonePulseLifecycleListener owner) {
            if (FlectonePulseAPI.isDisabling()) return new Attempt(Status.NOT_READY, null);
            FlectonePulse instance = FlectonePulseAPI.getInstance();
            if (instance == null || !instance.isReady()) return new Attempt(Status.NOT_READY, null);

            AddonRegistry registry = instance.get(AddonRegistry.class);
            if (registry == null) return new Attempt(Status.UNAVAILABLE, null);

            // Clean up any stale FlectoneGrowthAddon left behind by an abrupt plugin-manager reload
            // (compare by class name so it matches even across replaced plugin classloaders).
            registry.getAddon(ADDON_ID)
                    .filter(existing -> existing.getClass().getName().equals(FlectoneGrowthAddon.class.getName()))
                    .ifPresent(registry::unregister);

            FlectoneGrowthAddon addon = new FlectoneGrowthAddon(owner);
            registry.register(addon);
            return new Attempt(Status.REGISTERED, addon);
        }

        static void unregister(Object handle) {
            if (!(handle instanceof AddonInitializer addon)) return;
            if (FlectonePulseAPI.isDisabling()) return;
            FlectonePulse instance = FlectonePulseAPI.getInstance();
            if (instance == null || !instance.isReady()) return;
            AddonRegistry registry = instance.get(AddonRegistry.class);
            if (registry != null) {
                registry.unregister(addon);
            }
        }
    }

    /**
     * External {@link AddonInitializer} registered with FlectonePulse 1.16.0+'s
     * {@link AddonRegistry}. Deliberately lacks a public no-arg constructor so it is
     * strictly an external plugin-registered addon (never treated as a standalone
     * {@code FlectonePulse/addons/} jar).
     */
    @Addon(
            id = ADDON_ID,
            name = "FlectoneGrowth",
            version = BuildVersion.VERSION,
            authors = {"MISQZY"}
    )
    public static final class FlectoneGrowthAddon implements AddonInitializer {
        private final WeakReference<FlectonePulseLifecycleListener> owner;
        private volatile boolean enabledOnce;
        private volatile boolean reloading;

        FlectoneGrowthAddon(FlectonePulseLifecycleListener owner) {
            this.owner = new WeakReference<>(owner);
        }

        @Override
        public void onEnable(FlectonePulse flectonePulse) {
            try {
                FlectonePulseLifecycleListener o = owner.get();
                if (o == null || o.disabled) return;
                if (reloading) {
                    reloading = false;
                    o.onAddonReloaded();
                } else if (!enabledOnce) {
                    enabledOnce = true;
                    // Deduplicated by FlectonePulseHealthCheck if startup already logged the same state,
                    // and catches late enablement when FlectonePulse finishes initializing after us.
                    o.logSummaryLater();
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Never propagate exceptions back into FlectonePulse's addon lifecycle
            }
        }

        @Override
        public void onDisable() {
            FlectonePulseLifecycleListener o = owner.get();
            if (o != null && !o.disabled && enabledOnce) {
                reloading = true;
            }
        }
    }

    /**
     * Legacy FlectonePulse (&lt; 1.16.0) listener fallback. Public so FlectonePulse
     * can invoke its annotated methods reflectively.
     */
    public static final class Pulses implements PulseListener {
        // Weak: FlectonePulse holds this object permanently, and must not keep the listener (and our plugin) alive.
        private final WeakReference<FlectonePulseLifecycleListener> owner;

        private Pulses(FlectonePulseLifecycleListener owner) {
            this.owner = new WeakReference<>(owner);
        }

        /** @return {@code false} if FlectonePulse isn't ready to take listeners yet. */
        static boolean register(FlectonePulseLifecycleListener owner) {
            ListenerRegistry registry = FlectonePulseAccess.tryGet(ListenerRegistry.class);
            if (registry == null) return false;
            registry.registerPermanent(new Pulses(owner));
            return true;
        }

        @Pulse(priority = Event.Priority.MONITOR)
        public Event onReload(ReloadEvent event) {
            try {
                FlectonePulseLifecycleListener o = owner.get();
                if (o != null && !o.disabled && event.type() == ReloadEvent.Type.END) {
                    o.onFlectonePulseReloaded(event.isSuccessful(),
                            event.reloadException() != null ? event.reloadException().getMessage() : null);
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Never propagate exceptions or linkage mismatches back into FlectonePulse's event bus
            }
            return event;
        }

        @Pulse(priority = Event.Priority.MONITOR)
        public Event onEnable(EnableEvent event) {
            try {
                FlectonePulseLifecycleListener o = owner.get();
                if (o != null && !o.disabled && event.type() == EnableEvent.Type.READY) {
                    o.logSummaryLater();
                }
            } catch (RuntimeException | LinkageError ignored) {
                // Never propagate exceptions or linkage mismatches back into FlectonePulse's event bus
            }
            return event;
        }
    }
}
