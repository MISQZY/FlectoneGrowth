package org.misqzy.flectonegrowth.bukkit;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Per-player cache for {@link BukkitPlayerAdapter#isGrowthBlocked()}.
 *
 * <p>Keys on {@code (world, bx, by, bz, quantizedWidth, quantizedHeight)} so
 * a stationary player who grows taller or changes pose (sneaking/swimming)
 * always re-scans headroom instead of reusing a stale {@code false} and
 * suffocating in a ceiling.</p>
 */
public final class GrowthBlockCache {

    private static final Map<UUID, Entry> CACHE = new ConcurrentHashMap<>();

    private GrowthBlockCache() {}

    static boolean compute(UUID uuid, UUID world, int x, int y, int z,
                           int widthCentis, int heightCentis, BooleanSupplier scan) {
        return CACHE.compute(uuid, (id, cached) ->
                (cached != null && cached.matches(world, x, y, z, widthCentis, heightCentis))
                        ? cached
                        : new Entry(world, x, y, z, widthCentis, heightCentis, scan.getAsBoolean())
        ).blocked();
    }

    /** Forgets {@code uuid}'s cached result (call on quit or when scale changes). */
    public static void forget(UUID uuid) {
        CACHE.remove(uuid);
    }

    /** Clears every cached entry (call on plugin disable and reload). */
    public static void clear() {
        CACHE.clear();
    }

    private record Entry(UUID world, int x, int y, int z, int widthCentis, int heightCentis, boolean blocked) {
        boolean matches(UUID world, int x, int y, int z, int widthCentis, int heightCentis) {
            return this.x == x && this.y == y && this.z == z
                    && this.widthCentis == widthCentis && this.heightCentis == heightCentis
                    && this.world.equals(world);
        }
    }
}
