package org.misqzy.flectonegrowth.common.event;

import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;

/**
 * Platform-independent callback hook notified by {@link org.misqzy.flectonegrowth.common.service.GrowthEngine}
 * whenever an online player's scale, gender, or max-growth state transitions.
 * Platform modules (e.g. Bukkit) bridge these callbacks to native plugin events.
 */
public interface GrowthEventListener {

    GrowthEventListener NOOP = new GrowthEventListener() {};

    enum ScaleChangeReason {
        LOAD,
        GROWTH_TICK,
        CUSTOM_SET,
        CUSTOM_REMOVED,
        GENDER_CHANGE,
        RELOAD,
        NETWORK_SYNC,
        RESPAWN
    }

    enum GenderChangeReason {
        COMMAND,
        NETWORK_SYNC
    }

    default void onScaleChanged(PlatformPlayer player, double previousScale, double newScale, ScaleChangeReason reason) {}

    default void onGenderChanged(PlatformPlayer player, Gender previousGender, Gender newGender, GenderChangeReason reason) {}

    default void onMaxGrowthReached(PlatformPlayer player, Gender gender, double finalScale) {}
}
