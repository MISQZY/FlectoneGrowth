package org.misqzy.flectonegrowth.bukkit;

import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.plugin.IllegalPluginAccessException;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;

import java.lang.reflect.Method;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Unified {@link Scheduler} for both classic Bukkit/Spigot/Paper servers
 * ({@code org.bukkit.scheduler.BukkitScheduler}) and Folia servers
 * ({@code GlobalRegionScheduler} / {@code EntityScheduler} / {@code AsyncScheduler}
 * resolved reflectively so one JAR compiles against Spigot 1.20.5 and runs
 * everywhere).
 *
 * <p>Guards every scheduling call against plugin disable so in-flight async
 * callbacks finishing during shutdown never spam {@link IllegalPluginAccessException}.</p>
 */
@RequiredArgsConstructor
public final class BukkitScheduler implements Scheduler {

    private static final long MILLIS_PER_TICK = 50L;
    private static final ScheduledTask NO_OP_TASK = () -> {};
    private static final FoliaBridge FOLIA = FoliaBridge.tryInit();

    private final JavaPlugin plugin;

    /** {@code true} when running on a Folia (regionized multithreaded) server. */
    public static boolean isFolia() {
        return FOLIA != null;
    }

    /** {@code true} when on the classic Bukkit primary thread or Folia's global tick thread. */
    public static boolean isGlobalThread() {
        if (FOLIA != null) return FOLIA.isGlobalTickThread();
        return Bukkit.isPrimaryThread();
    }

    /** Schedules {@code task} on the global thread (main thread on Bukkit, GlobalRegionScheduler on Folia). */
    public static void runGlobal(JavaPlugin plugin, Runnable task) {
        if (plugin == null || !plugin.isEnabled()) return;
        if (FOLIA != null) {
            FOLIA.runGlobal(plugin, task);
            return;
        }
        try {
            Bukkit.getScheduler().runTask(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }

    @Override
    public void runAsync(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (FOLIA != null) {
            FOLIA.runAsync(plugin, task);
            return;
        }
        try {
            Bukkit.getScheduler().runTaskAsynchronously(plugin, task);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }

    @Override
    public void runSync(Runnable task) {
        if (!plugin.isEnabled()) return;
        if (FOLIA != null) {
            if (FOLIA.isGlobalTickThread()) {
                task.run();
            } else {
                FOLIA.runGlobal(plugin, task);
            }
            return;
        }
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
    public void runForPlayer(UUID playerUuid, Runnable task) {
        if (!plugin.isEnabled()) return;
        if (FOLIA != null) {
            Player player = playerUuid != null ? Bukkit.getPlayer(playerUuid) : null;
            if (player != null) {
                FOLIA.runEntity(plugin, player, task);
            } else {
                FOLIA.runGlobal(plugin, task);
            }
            return;
        }
        runSync(task);
    }

    @Override
    public void runForPlayerDelayed(UUID playerUuid, Runnable task, long delayTicks) {
        if (!plugin.isEnabled()) return;
        long safeDelay = Math.max(1L, delayTicks);
        if (FOLIA != null) {
            Player player = playerUuid != null ? Bukkit.getPlayer(playerUuid) : null;
            if (player != null) {
                FOLIA.runEntityDelayed(plugin, player, task, safeDelay);
            }
            return;
        }
        try {
            Bukkit.getScheduler().runTaskLater(plugin, task, safeDelay);
        } catch (IllegalPluginAccessException ignored) {
            // Plugin disabled between check and schedule
        }
    }

    @Override
    public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) {
        if (!plugin.isEnabled()) return NO_OP_TASK;
        long delayTicks = Math.max(0L, delayMillis / MILLIS_PER_TICK);
        long periodTicks = Math.max(1L, periodMillis / MILLIS_PER_TICK);
        if (FOLIA != null) {
            return FOLIA.runGlobalTimer(plugin, task, Math.max(1L, delayTicks), periodTicks);
        }
        try {
            BukkitTask bukkitTask = Bukkit.getScheduler().runTaskTimer(plugin, task, delayTicks, periodTicks);
            return bukkitTask::cancel;
        } catch (IllegalPluginAccessException ignored) {
            return NO_OP_TASK;
        }
    }

    /** Reflective bridge to Folia's {@code GlobalRegionScheduler}, {@code AsyncScheduler}, and {@code EntityScheduler}. */
    private static final class FoliaBridge {
        private final Method getGlobalScheduler;
        private final Method getAsyncScheduler;
        private final Method isGlobalTickThread;
        private final Method globalRun;
        private final Method globalRunAtFixedRate;
        private final Method asyncRunNow;
        private final Method entityGetScheduler;
        private final Method entityRun;
        private final Method entityRunDelayed;
        private final Method scheduledTaskCancel;

        private FoliaBridge(Method getGlobalScheduler, Method getAsyncScheduler, Method isGlobalTickThread,
                            Method globalRun, Method globalRunAtFixedRate, Method asyncRunNow,
                            Method entityGetScheduler, Method entityRun, Method entityRunDelayed,
                            Method scheduledTaskCancel) {
            this.getGlobalScheduler = getGlobalScheduler;
            this.getAsyncScheduler = getAsyncScheduler;
            this.isGlobalTickThread = isGlobalTickThread;
            this.globalRun = globalRun;
            this.globalRunAtFixedRate = globalRunAtFixedRate;
            this.asyncRunNow = asyncRunNow;
            this.entityGetScheduler = entityGetScheduler;
            this.entityRun = entityRun;
            this.entityRunDelayed = entityRunDelayed;
            this.scheduledTaskCancel = scheduledTaskCancel;
        }

        static FoliaBridge tryInit() {
            try {
                Class.forName("io.papermc.paper.threadedregions.RegionizedServer");
                Class<?> globalCls = Class.forName("io.papermc.paper.threadedregions.scheduler.GlobalRegionScheduler");
                Class<?> asyncCls = Class.forName("io.papermc.paper.threadedregions.scheduler.AsyncScheduler");
                Class<?> entitySchedCls = Class.forName("io.papermc.paper.threadedregions.scheduler.EntityScheduler");
                Class<?> taskCls = Class.forName("io.papermc.paper.threadedregions.scheduler.ScheduledTask");

                return new FoliaBridge(
                        Bukkit.class.getMethod("getGlobalRegionScheduler"),
                        Bukkit.class.getMethod("getAsyncScheduler"),
                        Bukkit.class.getMethod("isGlobalTickThread"),
                        globalCls.getMethod("run", Plugin.class, Consumer.class),
                        globalCls.getMethod("runAtFixedRate", Plugin.class, Consumer.class, long.class, long.class),
                        asyncCls.getMethod("runNow", Plugin.class, Consumer.class),
                        Entity.class.getMethod("getScheduler"),
                        entitySchedCls.getMethod("run", Plugin.class, Consumer.class, Runnable.class),
                        entitySchedCls.getMethod("runDelayed", Plugin.class, Consumer.class, Runnable.class, long.class),
                        taskCls.getMethod("cancel")
                );
            } catch (ClassNotFoundException | NoSuchMethodException | LinkageError ignored) {
                return null;
            }
        }

        boolean isGlobalTickThread() {
            try {
                return Boolean.TRUE.equals(isGlobalTickThread.invoke(null));
            } catch (ReflectiveOperationException e) {
                return false;
            }
        }

        void runGlobal(JavaPlugin plugin, Runnable task) {
            try {
                Object scheduler = getGlobalScheduler.invoke(null);
                Consumer<Object> wrapper = ignored -> task.run();
                globalRun.invoke(scheduler, plugin, wrapper);
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia GlobalRegionScheduler.run", e);
            }
        }

        ScheduledTask runGlobalTimer(JavaPlugin plugin, Runnable task, long delayTicks, long periodTicks) {
            try {
                Object scheduler = getGlobalScheduler.invoke(null);
                Consumer<Object> wrapper = ignored -> task.run();
                Object handle = globalRunAtFixedRate.invoke(scheduler, plugin, wrapper, delayTicks, periodTicks);
                return () -> cancelHandle(plugin, handle);
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia GlobalRegionScheduler.runAtFixedRate", e);
                return NO_OP_TASK;
            }
        }

        void runAsync(JavaPlugin plugin, Runnable task) {
            try {
                Object scheduler = getAsyncScheduler.invoke(null);
                Consumer<Object> wrapper = ignored -> task.run();
                asyncRunNow.invoke(scheduler, plugin, wrapper);
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia AsyncScheduler.runNow", e);
            }
        }

        void runEntity(JavaPlugin plugin, Entity entity, Runnable task) {
            try {
                Object entityScheduler = entityGetScheduler.invoke(entity);
                Consumer<Object> wrapper = ignored -> task.run();
                Object scheduled = entityRun.invoke(entityScheduler, plugin, wrapper, null);
                if (scheduled == null) {
                    // Entity already retired before scheduling -> run fallback on global scheduler for callbacks.
                    runGlobal(plugin, task);
                }
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia EntityScheduler.run", e);
            }
        }

        void runEntityDelayed(JavaPlugin plugin, Entity entity, Runnable task, long delayTicks) {
            try {
                Object entityScheduler = entityGetScheduler.invoke(entity);
                Consumer<Object> wrapper = ignored -> task.run();
                entityRunDelayed.invoke(entityScheduler, plugin, wrapper, null, delayTicks);
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia EntityScheduler.runDelayed", e);
            }
        }

        private void cancelHandle(JavaPlugin plugin, Object handle) {
            if (handle == null) return;
            try {
                scheduledTaskCancel.invoke(handle);
            } catch (ReflectiveOperationException e) {
                PluginLog.warn(plugin.getLogger(), "Folia ScheduledTask.cancel", e);
            }
        }
    }
}
