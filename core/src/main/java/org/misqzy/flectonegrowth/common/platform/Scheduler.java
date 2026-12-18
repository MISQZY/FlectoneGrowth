package org.misqzy.flectonegrowth.common.platform;

import java.util.UUID;

/**
 * Platform-agnostic scheduler contract. The Bukkit module implements this
 * with {@code org.bukkit.scheduler.BukkitScheduler} on Spigot/Paper and with
 * Folia's {@code GlobalRegionScheduler} / {@code EntityScheduler} /
 * {@code AsyncScheduler} when running on Folia.
 */
public interface Scheduler {

    void runAsync(Runnable task);

    /** Runs on the platform's global/primary thread (Bukkit main thread or Folia GlobalRegionScheduler). */
    void runSync(Runnable task);

    /**
     * Runs {@code task} on the thread owning {@code playerUuid} (main thread on
     * Spigot/Paper, or the player's entity region thread on Folia).
     */
    default void runForPlayer(UUID playerUuid, Runnable task) {
        runSync(task);
    }

    /**
     * Runs {@code task} after {@code delayTicks} ticks on the thread owning
     * {@code playerUuid} (main thread on Spigot/Paper, or the player's entity
     * scheduler on Folia).
     */
    default void runForPlayerDelayed(UUID playerUuid, Runnable task, long delayTicks) {
        runForPlayer(playerUuid, task);
    }

    ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis);
}
