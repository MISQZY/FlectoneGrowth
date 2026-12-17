package org.misqzy.flectonegrowth.bukkit.integration;

import org.bukkit.Bukkit;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.platform.Scheduler;

/**
 * Isolates {@link PlaceholderAPIHook} (which subclasses {@code PlaceholderExpansion})
 * from {@code FlectoneGrowthPlugin}'s field declarations so reflecting over the main
 * plugin class never triggers {@code NoClassDefFoundError} when PlaceholderAPI is absent.
 */
public interface PlaceholderBridge {

    void register();

    void unregister();

    void clearCache();

    static PlaceholderBridge tryCreate(FlectoneGrowthCore core, Scheduler scheduler) {
        if (!Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) return null;
        try {
            return Factory.create(core, scheduler);
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    final class Factory {
        private Factory() {}

        static PlaceholderBridge create(FlectoneGrowthCore core, Scheduler scheduler) {
            PlaceholderAPIHook hook = new PlaceholderAPIHook(core, scheduler);
            return new PlaceholderBridge() {
                @Override
                public void register() {
                    if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                        hook.register();
                    }
                }

                @Override
                public void unregister() {
                    hook.clearCache();
                    if (Bukkit.getPluginManager().isPluginEnabled("PlaceholderAPI")) {
                        hook.unregister();
                    }
                }

                @Override
                public void clearCache() {
                    hook.clearCache();
                }
            };
        }
    }
}
