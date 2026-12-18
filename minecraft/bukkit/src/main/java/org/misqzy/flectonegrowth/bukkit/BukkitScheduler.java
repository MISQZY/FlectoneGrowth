package org.misqzy.flectonegrowth.bukkit;

import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;

/**
 * {@code org.bukkit.scheduler.BukkitScheduler}-backed {@link Scheduler}.
 * Guards every scheduling call against plugin disable so in-flight async
 * callbacks finishing during shutdown never spam {@link IllegalPluginAccessException}.
 */
@RequiredArgsConstructor
public final class BukkitScheduler implements Scheduler {

    private static final long MILLIS_PER_TICK = 50L;
    private static final ScheduledTask NO_OP_TASK = () -> {};

    private final JavaPlugin plugin;

    @Override
    public void runAsync(Runnable task) {
        if (!plugin.isEnabled()) return;
        try {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }

    @Override
    public void runSync(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (Bukkit.isPrimaryThread()) {
            task.run();
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }

    @Override
    public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) {
        if (!plugin.isEnabled()) return NO_OP_TASK;
        long delayTicks = Math.max(0L, delayMillis / MILLIS_PER_TICK);
        long periodTicks = Math.max(1L, periodMillis / MILLIS_PER_TICK);
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NO_OP_TASK;
        }
    }
}
