package org.misqzy.flectonegrowth.bukkit.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;
import org.misqzy.flectonegrowth.common.service.ScaleMath;

/**
 * Fired whenever FlectoneGrowth updates an online player's applied scale
 * (natural growth tick, custom height set/removed, gender change, reload,
 * cross-server sync, or initial load/respawn adjustment).
 */
public final class PlayerScaleChangeEvent extends PlayerEvent {

    public enum Reason {
        LOAD,
        GROWTH_TICK,
        CUSTOM_SET,
        CUSTOM_REMOVED,
        GENDER_CHANGE,
        RELOAD,
        NETWORK_SYNC,
        RESPAWN
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final double previousScale;
    private final double newScale;
    private final Reason reason;

    public PlayerScaleChangeEvent(@NotNull Player who, double previousScale, double newScale, @NotNull Reason reason) {
        super(who);
        this.previousScale = previousScale;
        this.newScale = newScale;
        this.reason = reason;
    }

    /** Raw Bukkit scale attribute value before this update. */
    public double getPreviousScale() {
        return previousScale;
    }

    /** Raw Bukkit scale attribute value after this update. */
    public double getNewScale() {
        return newScale;
    }

    /** Height in meters before this update. */
    public double getPreviousHeight() {
        return ScaleMath.toMeters(previousScale);
    }

    /** Height in meters after this update. */
    public double getNewHeight() {
        return ScaleMath.toMeters(newScale);
    }

    /** What caused this scale update. */
    public @NotNull Reason getReason() {
        return reason;
    }

    @Override
    public @NotNull HandlerList getHandlers() {
        return HANDLERS;
    }

    public static @NotNull HandlerList getHandlerList() {
        return HANDLERS;
    }
}
