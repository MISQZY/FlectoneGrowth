package org.misqzy.flectonegrowth.bukkit;

import org.junit.jupiter.api.Test;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class FoliaSchedulerTest {

    @Test
    void detectsNonFoliaRuntimeCleanlyWithoutLinkageErrors() {
        assertFalse(BukkitScheduler.isFolia());
    }

    @Test
    void schedulerDefaultPerPlayerMethodsDelegateToRunSync() {
        AtomicInteger syncRuns = new AtomicInteger();
        Scheduler scheduler = new Scheduler() {
            @Override public void runAsync(Runnable task) { task.run(); }
            @Override public void runSync(Runnable task) { syncRuns.incrementAndGet(); task.run(); }
            @Override public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) { return () -> {}; }
        };

        AtomicInteger executed = new AtomicInteger();
        UUID uuid = UUID.randomUUID();
        scheduler.runForPlayer(uuid, executed::incrementAndGet);
        scheduler.runForPlayerDelayed(uuid, executed::incrementAndGet, 1L);

        assertEquals(2, syncRuns.get());
        assertEquals(2, executed.get());
    }
}
