package org.misqzy.flectonegrowth.bukkit;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

class GrowthBlockCacheTest {

    @AfterEach
    void tearDown() {
        GrowthBlockCache.clear();
    }

    @Test
    void rescansWhenHeightChangesAtSameBlockPosition() {
        UUID player = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        AtomicInteger scans = new AtomicInteger();

        // Small player under a low ceiling: not blocked yet
        boolean first = GrowthBlockCache.compute(player, world, 10, 64, 10, 30, 90, () -> {
            scans.incrementAndGet();
            return false;
        });
        assertFalse(first);
        assertEquals(1, scans.get());

        // Same block, same dimensions -> cached hit
        boolean second = GrowthBlockCache.compute(player, world, 10, 64, 10, 30, 90, () -> {
            scans.incrementAndGet();
            return true;
        });
        assertFalse(second);
        assertEquals(1, scans.get());

        // Stationary player grew taller -> MUST rescan so they don't suffocate in ceiling!
        boolean third = GrowthBlockCache.compute(player, world, 10, 64, 10, 50, 150, () -> {
            scans.incrementAndGet();
            return true;
        });
        assertTrue(third);
        assertEquals(2, scans.get());
    }

    @Test
    void expiresCachedResultAfterTtlSoStationaryPlayerSeesBlockChanges() {
        UUID player = UUID.randomUUID();
        UUID world = UUID.randomUUID();
        AtomicInteger scans = new AtomicInteger();

        long t0 = 1_000_000_000L;
        assertTrue(GrowthBlockCache.compute(player, world, 100, 640, 100, 60, 180, t0, () -> {
            scans.incrementAndGet();
            return true;
        }));
        assertEquals(1, scans.get());

        // Within TTL -> cache hit
        assertTrue(GrowthBlockCache.compute(player, world, 100, 640, 100, 60, 180, t0 + 1_000_000_000L, () -> {
            scans.incrementAndGet();
            return false;
        }));
        assertEquals(1, scans.get());

        // Past TTL -> rescans and picks up that ceiling block was broken
        assertFalse(GrowthBlockCache.compute(player, world, 100, 640, 100, 60, 180, t0 + GrowthBlockCache.TTL_NANOS + 1L, () -> {
            scans.incrementAndGet();
            return false;
        }));
        assertEquals(2, scans.get());
    }
}
