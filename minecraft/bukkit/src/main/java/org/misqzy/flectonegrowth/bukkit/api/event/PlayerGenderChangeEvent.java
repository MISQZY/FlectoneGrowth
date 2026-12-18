package org.misqzy.flectonegrowth.bukkit.api.event;

import org.bukkit.entity.Player;
import org.bukkit.event.HandlerList;
import org.bukkit.event.player.PlayerEvent;
import org.jetbrains.annotations.NotNull;

/**
 * Fired when an online player's configured gender changes via command or
 * cross-server network sync.
 */
public final class PlayerGenderChangeEvent extends PlayerEvent {

    public enum Reason {
        COMMAND,
        NETWORK_SYNC
    }

    private static final HandlerList HANDLERS = new HandlerList();

    private final String previousGender;
    private final String newGender;
    private final Reason reason;

    public PlayerGenderChangeEvent(@NotNull Player who, @NotNull String previousGender,
                                   @NotNull String newGender, @NotNull Reason reason) {
        super(who);
        this.previousGender = previousGender;
        this.newGender = newGender;
        this.reason = reason;
    }

    /** Previous gender key (from {@code gender.yml}). */
    public @NotNull String getPreviousGender() {
        return previousGender;
    }

    /** New gender key (from {@code gender.yml}). */
    public @NotNull String getNewGender() {
        return newGender;
    }

    /** Whether this change originated locally or from cross-server sync. */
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
