package org.misqzy.flectonegrowth.bukkit;

import lombok.RequiredArgsConstructor;
import net.kyori.adventure.text.Component;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.entity.Player;
import org.bukkit.util.BoundingBox;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;

import java.util.UUID;

/**
 * Wraps a live Bukkit {@link Player} as a {@link PlatformPlayer}. Created
 * fresh per call site rather than cached, since it is a thin, stateless view
 * over the live Bukkit object - caching it would risk holding a stale
 * reference across a respawn/teleport.
 */
@RequiredArgsConstructor
public final class BukkitPlayerAdapter implements PlatformPlayer {

    private static final long TICKS_PER_SECOND = 20L;

    /**
     * Resolved once via {@link Registry#ATTRIBUTE} so this binary works across
     * both MC 1.20.5–1.21.1 ({@code generic.scale}) and MC 1.21.2–26.2+
     * ({@code scale}) without triggering {@link NoSuchFieldError} or
     * {@link IncompatibleClassChangeError}.
     */
    private static final Attribute SCALE_ATTRIBUTE = resolveScaleAttribute();

    private static Attribute resolveScaleAttribute() {
        Attribute attr = Registry.ATTRIBUTE.get(NamespacedKey.minecraft("scale"));
        return attr != null ? attr : Registry.ATTRIBUTE.get(NamespacedKey.minecraft("generic.scale"));
    }

    // Not @Getter - the public accessor is intentionally named bukkit(), not
    // player(), so it stays hand-written rather than fighting Lombok's
    // fluent-accessor-name-matches-field-name convention.
    private final Player player;

    public Player bukkit() {
        return player;
    }

    @Override public UUID uuid() { return player.getUniqueId(); }
    @Override public String name() { return player.getName(); }
    @Override public boolean isOnline() { return player.isOnline(); }
    @Override public boolean hasPermission(String permission) { return player.hasPermission(permission); }
    @Override public void sendMessage(Component component) { LegacyText.send(player, component); }

    @Override
    public long playedSeconds() {
        return player.getStatistic(Statistic.PLAY_ONE_MINUTE) / TICKS_PER_SECOND;
    }

    @Override
    public Double currentScale() {
        if (SCALE_ATTRIBUTE == null) return null;
        AttributeInstance attr = player.getAttribute(SCALE_ATTRIBUTE);
        return attr != null ? attr.getBaseValue() : null;
    }

    @Override
    public void applyScale(double scale) {
        if (SCALE_ATTRIBUTE == null || !Double.isFinite(scale)) return;
        AttributeInstance attr = player.getAttribute(SCALE_ATTRIBUTE);
        if (attr != null) attr.setBaseValue(scale);
    }

    @Override
    public boolean isGrowthBlocked() {
        Location loc = player.getLocation();
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
        World world = player.getWorld();
        BoundingBox currentBox = player.getBoundingBox();

        // Check whether a slight upward/outward growth step would collide with
        // an impassable block (handles ceilings for max-scale > 1.0 as well as
        // narrow enclosures without pausing growth next to a single wall or
        // passable blocks like signs/carpets).
        return GrowthBlockCache.compute(player.getUniqueId(), world.getUID(), bx, by, bz,
                () -> scanForCollisions(world, currentBox));
    }

    private static boolean scanForCollisions(World world, BoundingBox currentBox) {
        // Test a small headroom/width growth margin above the player's current box.
        BoundingBox grown = currentBox.clone().expand(0.05, 0.0, 0.05, 0.05, 0.15, 0.05);
        int minX = (int) Math.floor(grown.getMinX());
        int maxX = (int) Math.floor(grown.getMaxX());
        int minY = (int) Math.floor(grown.getMinY());
        int maxY = (int) Math.floor(grown.getMaxY());
        int minZ = (int) Math.floor(grown.getMinZ());
        int maxZ = (int) Math.floor(grown.getMaxZ());

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY; y++) {
                    var block = world.getBlockAt(x, y, z);
                    if (block.isPassable()) continue;
                    var shape = block.getCollisionShape();
                    for (BoundingBox box : shape.getBoundingBoxes()) {
                        BoundingBox shifted = box.clone().shift(x, y, z);
                        if (shifted.overlaps(grown) && !shifted.overlaps(currentBox)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
