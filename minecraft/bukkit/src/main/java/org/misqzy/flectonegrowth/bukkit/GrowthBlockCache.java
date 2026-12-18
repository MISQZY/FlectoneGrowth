package org.misqzy.flectonegrowth.bukkit;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;

/**
 * Short-lived per-player cache for {@link BukkitPlayerAdapter#isGrowthBlocked()}.
 *
 * <p>Keys on {@code (world, quantizedX, quantizedY, quantizedZ, quantizedWidth, quantizedHeight)}
 * with a short monotonic TTL ({@link #TTL_NANOS}) so sub-block movement, growth/pose changes,
 * and nearby block edits around a stationary player always trigger a fresh scan.</p>
 */
public final class GrowthBlockCache {

    static final long TTL_NANOS = 2_500_000_000L; // 2.5 seconds

    private static final Map<UUID, Entry> CACHE = new ConcurrentHashMap<>();

    private GrowthBlockCache() {}

    static boolean compute(UUID uuid, UUID world, int x, int y, int z,
                           int widthCentis, int heightCentis, BooleanSupplier scan) {
        return compute(uuid, world, x, y, z, widthCentis, heightCentis, System.nanoTime(), scan);
    }

    static boolean compute(UUID uuid, UUID world, int x, int y, int z,
                           int widthCentis, int heightCentis, long nowNanos, BooleanSupplier scan) {
        return CACHE.compute(uuid, (id, cached) ->
                (cached != null && cached.matches(world, x, y, z, widthCentis, heightCentis, nowNanos))
                        ? cached
                        : new Entry(world, x, y, z, widthCentis, heightCentis, nowNanos, scan.getAsBoolean())
        ).blocked();
    }

    /** Forgets {@code uuid}'s cached result (call on quit, world change, respawn, or scale change). */
    public static void forget(UUID uuid) {
        CACHE.remove(uuid);
    }

    /** Clears every cached entry (call on plugin disable and reload). */
    public static void clear() {
        CACHE.clear();
    }

    private record Entry(UUID world, int x, int y, int z, int widthCentis, int heightCentis,
                         long computedNanos, boolean blocked) {
        boolean matches(UUID world, int x, int y, int z, int widthCentis, int heightCentis, long nowNanos) {
            return (nowNanos - computedNanos) < TTL_NANOS
                    && this.x == x && this.y == y && this.z == z
                    && this.widthCentis == widthCentis && this.heightCentis == heightCentis
                    && this.world.equals(world);
        }
    }
}
