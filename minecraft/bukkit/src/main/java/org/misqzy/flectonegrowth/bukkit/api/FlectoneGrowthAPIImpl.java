package org.misqzy.flectonegrowth.bukkit.api;

import lombok.RequiredArgsConstructor;
import org.bukkit.entity.Player;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.domain.OfflineProfile;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;
import org.misqzy.flectonegrowth.common.service.ScaleMath;

import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.BiFunction;

/**
 * Default {@link FlectoneGrowthAPI} implementation, backed by thread-safe
 * {@link GrowthEngine#snapshotOnline(java.util.UUID)} reads from the live
 * {@link FlectoneGrowthCore}. Public only so {@code FlectoneGrowthPlugin} (a
 * different package) can construct and register it - other plugins should
 * only ever reference it through the {@link FlectoneGrowthAPI} interface.
 */
@RequiredArgsConstructor
public final class FlectoneGrowthAPIImpl implements FlectoneGrowthAPI {

    private final FlectoneGrowthCore core;

    @Override
    public Optional<Double> getHeight(Player player) {
        return query(player, (engine, snapshot) -> ScaleMath.toMeters(engine.effectiveScale(snapshot)));
    }

    @Override
    public Optional<Double> getScale(Player player) {
        return query(player, GrowthEngine::effectiveScale);
    }

    @Override
    public double getMinHeight() {
        return ScaleMath.toMeters(core.growthEngine().minScale());
    }

    @Override
    public Optional<Double> getMaxHeight(Player player) {
        return query(player, (engine, snapshot) -> ScaleMath.toMeters(engine.maxScaleFor(snapshot.gender())));
    }

    @Override
    public Optional<String> getGender(Player player) {
        return query(player, (engine, snapshot) -> snapshot.gender().key());
    }

    @Override
    public Optional<String> getGenderDisplayName(Player player) {
        return query(player, (engine, snapshot) -> core.genderDisplayName(snapshot.gender()));
    }

    @Override
    public Optional<String> getGenderDisplayName(Player player, String locale) {
        return query(player, (engine, snapshot) -> {
            String resolved = core.messages().resolveLocale(locale);
            return core.genderDisplayName(snapshot.gender(), resolved);
        });
    }

    @Override
    public Optional<Double> getGrowthProgress(Player player) {
        return query(player, GrowthEngine::growthProgress);
    }

    @Override
    public OptionalLong getGrowthRemainingSeconds(Player player) {
        OfflineProfile snapshot = snapshotFor(player);
        if (snapshot == null) return OptionalLong.empty();
        return OptionalLong.of(core.growthEngine().secondsUntilFullGrowth(snapshot));
    }

    @Override
    public Optional<Boolean> isAtMaxGrowth(Player player) {
        return query(player, GrowthEngine::isAtMaxGrowth);
    }

    @Override
    public Optional<Boolean> hasCustomScale(Player player) {
        return query(player, (engine, snapshot) -> snapshot.hasCustomScale());
    }

    private <T> Optional<T> query(Player player, BiFunction<GrowthEngine, OfflineProfile, T> function) {
        OfflineProfile snapshot = snapshotFor(player);
        if (snapshot == null) return Optional.empty();
        return Optional.ofNullable(function.apply(core.growthEngine(), snapshot));
    }

    private OfflineProfile snapshotFor(Player player) {
        if (player == null) return null;
        return core.growthEngine().snapshotOnline(player.getUniqueId());
    }
}
