package org.misqzy.flectonegrowth.bukkit.listener;

import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerChangedWorldEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerLocaleChangeEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.misqzy.flectonegrowth.bukkit.BukkitPlayerAdapter;
import org.misqzy.flectonegrowth.bukkit.GrowthBlockCache;
import org.misqzy.flectonegrowth.bukkit.UpdateNotifier;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;

import java.util.UUID;

/**
 * Drives the growth engine's player lifecycle from Bukkit events, including
 * delayed respawn/world-change hooks so scale sticks across attribute resets
 * and locale tracking so async PlaceholderAPI reads never touch Bukkit Player.
 */
@RequiredArgsConstructor
public final class PlayerConnectionListener implements Listener {

    private final JavaPlugin plugin;
    private final GrowthEngine growthEngine;
    private final UpdateNotifier updateNotifier;

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        growthEngine.loadPlayer(new BukkitPlayerAdapter(event.getPlayer()), null);
        updateNotifier.notifyIfPending(event.getPlayer());
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        UUID uuid = event.getPlayer().getUniqueId();
        growthEngine.unloadPlayer(uuid);
        GrowthBlockCache.forget(uuid);
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onLocaleChange(PlayerLocaleChangeEvent event) {
        growthEngine.updateClientLocale(event.getPlayer().getUniqueId(), event.getLocale());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onRespawn(PlayerRespawnEvent event) {
        scheduleScaleReapply(event.getPlayer());
    }

    @EventHandler(priority = EventPriority.MONITOR)
    public void onWorldChange(PlayerChangedWorldEvent event) {
        scheduleScaleReapply(event.getPlayer());
    }

    private void scheduleScaleReapply(Player player) {
        // The scale attribute's base value can be reset back to default as part of
        // respawn or multi-world plugins; scheduling one tick later is what sticks.
        GrowthBlockCache.forget(player.getUniqueId());
        if (!plugin.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTask(plugin, () -> {
                if (!player.isOnline()) return;
                growthEngine.reapplyIfLoaded(new BukkitPlayerAdapter(player));
            });
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }
}
