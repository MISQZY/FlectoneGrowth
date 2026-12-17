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
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/** Adapts a Bukkit {@link Player} to core's {@link PlatformPlayer} contract. */
@RequiredArgsConstructor
public final class BukkitPlayerAdapter implements PlatformPlayer {

    private static final long TICKS_PER_SECOND = 20L;
    private static final double SCALE_EPSILON = 1e-6;
    private static final AtomicBoolean MISSING_ATTRIBUTE_WARNED = new AtomicBoolean();
    private static final Logger LOGGER = Logger.getLogger("FlectoneGrowth");

    /**
     * Resolved dynamically via {@link Registry#ATTRIBUTE} instead of referencing
     * {@code Attribute.GENERIC_SCALE} directly: in MC 1.21.2+ {@code Attribute}
     * changed from an enum to an interface and {@code GENERIC_SCALE} was renamed
     * to {@code SCALE} ({@code minecraft:scale}).
     */
    private static final Attribute SCALE_ATTRIBUTE = resolveScaleAttribute();

    private static Attribute resolveScaleAttribute() {
        Attribute modern = Registry.ATTRIBUTE.get(NamespacedKey.minecraft("scale"));
        return modern != null ? modern : Registry.ATTRIBUTE.get(NamespacedKey.minecraft("generic.scale"));
    }

    private final Player player;

    @Override public UUID uuid() { return player.getUniqueId(); }
    @Override public String name() { return player.getName(); }
    @Override public boolean isOnline() { return player.isOnline(); }
    @Override public boolean hasPermission(String permission) { return player.hasPermission(permission); }
    @Override public String locale() { return player.getLocale(); }

    @Override
    public void sendMessage(Component component) {
        LegacyText.send(player, component);
    }

    @Override
    public long playedSeconds() {
        return player.getStatistic(Statistic.PLAY_ONE_MINUTE) / TICKS_PER_SECOND;
    }

    @Override
    public Double currentScale() {
        if (SCALE_ATTRIBUTE == null) {
            warnMissingScaleAttribute();
            return null;
        }
        AttributeInstance attr = player.getAttribute(SCALE_ATTRIBUTE);
        return attr != null ? attr.getBaseValue() : null;
    }

    @Override
    public void applyScale(double scale) {
        if (!Double.isFinite(scale)) return;
        if (SCALE_ATTRIBUTE == null) {
            warnMissingScaleAttribute();
            return;
        }
        AttributeInstance attr = player.getAttribute(SCALE_ATTRIBUTE);
        if (attr != null && Math.abs(attr.getBaseValue() - scale) >= SCALE_EPSILON) {
            attr.setBaseValue(scale);
            GrowthBlockCache.forget(player.getUniqueId());
        }
    }

    private static void warnMissingScaleAttribute() {
        if (MISSING_ATTRIBUTE_WARNED.compareAndSet(false, true)) {
            LOGGER.warning("Minecraft scale attribute (minecraft:scale / generic.scale) is unavailable on this server version; player height cannot be modified.");
        }
    }

    @Override
    public boolean isGrowthBlocked() {
        Location loc = player.getLocation();
        int bx = loc.getBlockX(), by = loc.getBlockY(), bz = loc.getBlockZ();
        World world = player.getWorld();
        BoundingBox currentBox = player.getBoundingBox();
        int widthCentis = (int) Math.round(currentBox.getWidthX() * 100.0);
        int heightCentis = (int) Math.round(currentBox.getHeight() * 100.0);

        return GrowthBlockCache.compute(player.getUniqueId(), world.getUID(), bx, by, bz,
                widthCentis, heightCentis, () -> scanForCollisions(world, currentBox));
    }

    /**
     * Checks whether growing slightly would clip into a ceiling above the player
     * OR squeeze the player between opposing walls (-X/+X or -Z/+Z), without
     * falsely pausing growth when standing next to a single wall, fence, or chest.
     */
    static boolean scanForCollisions(World world, BoundingBox currentBox) {
        // 1. Ceiling headroom check (upward only).
        BoundingBox ceilingProbe = currentBox.clone().expand(0.0, 0.0, 0.0, 0.0, 0.15, 0.0);
        if (overlapsAnySolid(world, ceilingProbe, currentBox)) return true;

        // 2. Opposing-wall squeeze check: only blocked if BOTH opposite sides collide.
        BoundingBox negX = currentBox.clone().expand(0.05, 0.0, 0.0, 0.0, 0.0, 0.0);
        BoundingBox posX = currentBox.clone().expand(0.0, 0.0, 0.0, 0.05, 0.0, 0.0);
        if (overlapsAnySolid(world, negX, currentBox) && overlapsAnySolid(world, posX, currentBox)) {
            return true;
        }

        BoundingBox negZ = currentBox.clone().expand(0.0, 0.0, 0.05, 0.0, 0.0, 0.0);
        BoundingBox posZ = currentBox.clone().expand(0.0, 0.0, 0.0, 0.0, 0.0, 0.05);
        return overlapsAnySolid(world, negZ, currentBox) && overlapsAnySolid(world, posZ, currentBox);
    }

    private static boolean overlapsAnySolid(World world, BoundingBox probe, BoundingBox currentBox) {
        int minX = (int) Math.floor(probe.getMinX());
        int maxX = (int) Math.floor(probe.getMaxX());
        int minY = (int) Math.floor(probe.getMinY());
        int maxY = (int) Math.floor(probe.getMaxY());
        int minZ = (int) Math.floor(probe.getMinZ());
        int maxZ = (int) Math.floor(probe.getMaxZ());

        for (int x = minX; x <= maxX; x++) {
            for (int z = minZ; z <= maxZ; z++) {
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                for (int y = minY; y <= maxY; y++) {
                    var block = world.getBlockAt(x, y, z);
                    if (block.isPassable()) continue;
                    var shape = block.getCollisionShape();
                    for (BoundingBox box : shape.getBoundingBoxes()) {
                        BoundingBox shifted = box.clone().shift(x, y, z);
                        if (shifted.overlaps(probe) && !shifted.overlaps(currentBox)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
