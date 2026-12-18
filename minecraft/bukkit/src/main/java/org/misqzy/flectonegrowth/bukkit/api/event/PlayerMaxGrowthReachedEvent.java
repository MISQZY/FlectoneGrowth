package org.misqzy.flectonegrowth.bukkit.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;
import org.misqzy.flectonegrowth.common.service.ScaleMath;

/**
 * Fired when an online player transitions to full natural growth (maximum scale
 * for their gender). Does not re-fire on subsequent logins once already grown.
 */
public final class PlayerMaxGrowthReachedEvent extends PlayerEvent {

    private static final HandlerList HANDLERS = new HandlerList();

    private final String gender;
    private final double scale;

    public PlayerMaxGrowthReachedEvent(@NotNull Player who, @NotNull String gender, double scale) {
        super(who);
        this.gender = gender;
        this.scale = scale;
    }

    /** The player's gender key at the time maximum growth was reached. */
    public @NotNull String getGender() {
        return gender;
    }

    /** The final raw Bukkit scale multiplier reached. */
    public double getScale() {
        return scale;
    }

    /** The final height in meters reached. */
    public double getHeight() {
        return ScaleMath.toMeters(scale);
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
