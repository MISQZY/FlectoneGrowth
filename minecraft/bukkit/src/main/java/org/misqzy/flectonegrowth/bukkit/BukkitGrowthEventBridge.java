package org.misqzy.flectonegrowth.bukkit;

import org.bukkit.Bukkit;
import org.bukkit.entity.Player;
import org.misqzy.flectonegrowth.bukkit.api.event.PlayerGenderChangeEvent;
import org.misqzy.flectonegrowth.bukkit.api.event.PlayerMaxGrowthReachedEvent;
import org.misqzy.flectonegrowth.bukkit.api.event.PlayerScaleChangeEvent;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.event.GrowthEventListener;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;

/** Bridges core {@link GrowthEventListener} callbacks into Bukkit's {@link org.bukkit.plugin.PluginManager} events. */
final class BukkitGrowthEventBridge implements GrowthEventListener {

    @Override
    public void onScaleChanged(PlatformPlayer player, double previousScale, double newScale, ScaleChangeReason reason) {
        Player bukkit = resolveBukkitPlayer(player);
        if (bukkit == null) return;
        Bukkit.getPluginManager().callEvent(new PlayerScaleChangeEvent(
                bukkit, previousScale, newScale, mapScaleReason(reason)));
    }

    @Override
    public void onGenderChanged(PlatformPlayer player, Gender previousGender, Gender newGender, GenderChangeReason reason) {
        Player bukkit = resolveBukkitPlayer(player);
        if (bukkit == null || previousGender == null || newGender == null) return;
        Bukkit.getPluginManager().callEvent(new PlayerGenderChangeEvent(
                bukkit, previousGender.key(), newGender.key(), mapGenderReason(reason)));
    }

    @Override
    public void onMaxGrowthReached(PlatformPlayer player, Gender gender, double finalScale) {
        Player bukkit = resolveBukkitPlayer(player);
        if (bukkit == null || gender == null) return;
        Bukkit.getPluginManager().callEvent(new PlayerMaxGrowthReachedEvent(bukkit, gender.key(), finalScale));
    }

    private static Player resolveBukkitPlayer(PlatformPlayer player) {
        if (player instanceof BukkitPlayerAdapter adapter) {
            return adapter.bukkitPlayer();
        }
        return player != null ? Bukkit.getPlayer(player.uuid()) : null;
    }

    private static PlayerScaleChangeEvent.Reason mapScaleReason(ScaleChangeReason reason) {
        return switch (reason) {
            case LOAD -> PlayerScaleChangeEvent.Reason.LOAD;
            case GROWTH_TICK -> PlayerScaleChangeEvent.Reason.GROWTH_TICK;
            case CUSTOM_SET -> PlayerScaleChangeEvent.Reason.CUSTOM_SET;
            case CUSTOM_REMOVED -> PlayerScaleChangeEvent.Reason.CUSTOM_REMOVED;
            case GENDER_CHANGE -> PlayerScaleChangeEvent.Reason.GENDER_CHANGE;
            case RELOAD -> PlayerScaleChangeEvent.Reason.RELOAD;
            case NETWORK_SYNC -> PlayerScaleChangeEvent.Reason.NETWORK_SYNC;
            case RESPAWN -> PlayerScaleChangeEvent.Reason.RESPAWN;
        };
    }

    private static PlayerGenderChangeEvent.Reason mapGenderReason(GenderChangeReason reason) {
        return switch (reason) {
            case COMMAND -> PlayerGenderChangeEvent.Reason.COMMAND;
            case NETWORK_SYNC -> PlayerGenderChangeEvent.Reason.NETWORK_SYNC;
        };
    }
}
