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

    public Player bukkitPlayer() { return player; }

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
        // Quantize to 0.1-block cells so sub-block steps out from under an overhang/stair re-scan.
        int qx = (int) Math.floor(loc.getX() * 10.0);
        int qy = (int) Math.floor(loc.getY() * 10.0);
        int qz = (int) Math.floor(loc.getZ() * 10.0);
        World world = player.getWorld();
        BoundingBox currentBox = player.getBoundingBox();
        int widthCentis = (int) Math.round(currentBox.getWidthX() * 100.0);
        int heightCentis = (int) Math.round(currentBox.getHeight() * 100.0);

        return GrowthBlockCache.compute(player.getUniqueId(), world.getUID(), qx, qy, qz,
                widthCentis, heightCentis, () -> scanForCollisions(world, currentBox));
    }

    /**
     * Checks whether growing slightly would clip into a ceiling above the player
     * OR squeeze the player between opposing walls (-X/+X or -Z/+Z), without
     * falsely pausing growth when standing next to a single wall, fence, or chest.
     *
     * <p>Probes strictly the newly claimed headroom/side volumes rather than
     * excluding boxes overlapping {@code currentBox}, so blocks the player already
     * partially clips into still block further growth instead of suffocating them.</p>
     */
    static boolean scanForCollisions(World world, BoundingBox currentBox) {
        double eps = 1e-4;
        double minX = currentBox.getMinX(), maxX = currentBox.getMaxX();
        double minY = currentBox.getMinY(), maxY = currentBox.getMaxY();
        double minZ = currentBox.getMinZ(), maxZ = currentBox.getMaxZ();

        // 1. Ceiling headroom check (strictly above currentBox top).
        BoundingBox ceilingProbe = new BoundingBox(minX + eps, maxY, minZ + eps, maxX - eps, maxY + 0.15, maxZ - eps);
        if (overlapsAnySolid(world, ceilingProbe)) return true;

        // 2. Opposing-wall squeeze check (strictly outside currentBox sides, slightly above floor).
        double sideMinY = minY + Math.min(0.05, Math.max(0.0, (maxY - minY) * 0.25));
        double sideMaxY = maxY - eps;
        if (sideMaxY <= sideMinY) return false;

        BoundingBox negX = new BoundingBox(minX - 0.05, sideMinY, minZ + eps, minX, sideMaxY, maxZ - eps);
        BoundingBox posX = new BoundingBox(maxX, sideMinY, minZ + eps, maxX + 0.05, sideMaxY, maxZ - eps);
        if (overlapsAnySolid(world, negX) && overlapsAnySolid(world, posX)) {
            return true;
        }

        BoundingBox negZ = new BoundingBox(minX + eps, sideMinY, minZ - 0.05, maxX - eps, sideMaxY, minZ);
        BoundingBox posZ = new BoundingBox(minX + eps, sideMinY, maxZ, maxX - eps, sideMaxY, maxZ + 0.05);
        return overlapsAnySolid(world, negZ) && overlapsAnySolid(world, posZ);
    }

    private static boolean overlapsAnySolid(World world, BoundingBox probe) {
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
                        if (shifted.overlaps(probe)) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }
}
