package org.misqzy.flectonegrowth.common.domain;

import lombok.Getter;
import lombok.experimental.Accessors;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-memory state for one online player. Replaces the three separate
 * customScales / genderCache / growthTimeCache maps the original plugin
 * kept in three unrelated classes - one profile per player is easier to
 * reason about and to invalidate on cross-server sync.
 *
 * <p>Getters are Lombok-generated ({@link Getter} + fluent {@link Accessors})
 * except {@link #customScale()} (unwraps the backing {@link AtomicReference},
 * not a raw field return). Setters stay hand-written: this class's existing
 * convention is bare-name fluent getters paired with {@code set}-prefixed
 * setters, a mix {@code @Accessors(fluent = true)} can't reproduce (it
 * renames both symmetrically). The constructor also stays hand-written -
 * only 2 of the 7 fields are constructor parameters, the rest keep their own
 * field-initializer defaults, which neither {@code @RequiredArgsConstructor}
 * nor {@code @AllArgsConstructor} can express.</p>
 */
public final class PlayerProfile {

    @Getter
    @Accessors(fluent = true)
    private final UUID uuid;
    private final AtomicReference<Double> customScale = new AtomicReference<>(null);
    @Getter
    @Accessors(fluent = true)
    private volatile Gender gender;
    /** -1 means "not yet assigned/loaded". */
    @Getter
    @Accessors(fluent = true)
    private volatile long targetGrowthSeconds = -1;

    /** Immutable persisted playtime snapshot (replaces four independent volatile fields to avoid torn reads). */
    private volatile PlayTime playTime;
    /** Monotonic {@link System#nanoTime()} start of the active counted session on this server, or {@code -1} if none. */
    private volatile long sessionStartNanos = -1L;
    /** Last scale applied on the main thread, so async readers (e.g. PlaceholderAPI) never call Bukkit/NMS off-thread. */
    private volatile Double lastAppliedScale;
    /** Last local statistic playtime sampled on the main thread when network sync is off. */
    private volatile LocalPlaytimeSample localPlaytimeSample;

    public record LocalPlaytimeSample(long seconds, long sampledNanos) {}

    public PlayerProfile(UUID uuid, Gender initialGender) {
        this.uuid = uuid;
        this.gender = initialGender;
    }

    public Double customScale() {
        return customScale.get();
    }

    public void setCustomScale(Double scale) {
        customScale.set(scale);
    }

    public boolean hasCustomScale() {
        return customScale.get() != null;
    }

    public void setGender(Gender gender) {
        this.gender = gender;
    }

    public void setTargetGrowthSeconds(long seconds) {
        this.targetGrowthSeconds = seconds;
    }

    public PlayTime playTime() {
        return playTime;
    }

    public long totalPlayedSeconds() {
        PlayTime pt = playTime;
        return pt != null ? pt.total() : 0L;
    }

    public long lastCheckpointSeconds() {
        PlayTime pt = playTime;
        return pt != null ? pt.last() : -1L;
    }

    public long firstJoinSeconds() {
        PlayTime pt = playTime;
        return pt != null ? pt.first() : -1L;
    }

    public int sessions() {
        PlayTime pt = playTime;
        return pt != null ? pt.sessions() : 0;
    }

    /** Hydrates the playtime snapshot atomically from a loaded/upserted {@link PlayTime} row. */
    public void setPlayTime(PlayTime playTime) {
        this.playTime = playTime;
    }

    /** Hydrates the playtime snapshot atomically from individual fields. */
    public void setPlayTime(long total, long last, long first, int sessions) {
        this.playTime = new PlayTime(first, last, total, sessions);
    }

    /** Marks the start of an active counted session using a monotonic {@link System#nanoTime()} timestamp. */
    public void startSession(long startNanos) {
        this.sessionStartNanos = startNanos;
    }

    /** Clears the active session (e.g. when this server is excluded from playtime counting). */
    public void clearSession() {
        this.sessionStartNanos = -1L;
    }

    public boolean hasActiveSession() {
        return sessionStartNanos >= 0L;
    }

    /** Whole seconds elapsed in the current active session, immune to wall-clock / NTP jumps. */
    public long sessionElapsedSeconds(long nowNanos) {
        long start = sessionStartNanos;
        if (start < 0L) return 0L;
        long elapsedNanos = nowNanos - start;
        return elapsedNanos > 0L ? elapsedNanos / 1_000_000_000L : 0L;
    }

    /** Atomically advances the persisted baseline after a checkpoint or batch playtime addition. */
    public void addPersistedPlayTime(long deltaSeconds) {
        if (deltaSeconds <= 0L) return;
        PlayTime current = playTime;
        if (current != null) {
            playTime = new PlayTime(current.first(), current.last(), current.total() + deltaSeconds, current.sessions());
        }
    }

    public Double lastAppliedScale() {
        return lastAppliedScale;
    }

    public void setLastAppliedScale(double scale) {
        this.lastAppliedScale = scale;
    }

    public void sampleLocalPlaytime(long seconds, long nowNanos) {
        this.localPlaytimeSample = new LocalPlaytimeSample(Math.max(0L, seconds), nowNanos);
    }

    /** Estimated local playtime from the last main-thread sample without touching Bukkit/NMS. */
    public long estimatedLocalPlaytimeSeconds(long nowNanos) {
        LocalPlaytimeSample sample = localPlaytimeSample;
        if (sample == null) return 0L;
        long elapsedNanos = nowNanos - sample.sampledNanos();
        long elapsedSeconds = elapsedNanos > 0L ? elapsedNanos / 1_000_000_000L : 0L;
        return sample.seconds() + elapsedSeconds;
    }
}
