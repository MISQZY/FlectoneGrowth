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
    private volatile Double customScale;
    @Getter
    @Accessors(fluent = true)
    private volatile Gender gender;
    /** -1 means "not yet assigned/loaded". */
    @Getter
    @Accessors(fluent = true)
    private volatile long targetGrowthSeconds = -1;

    /** Immutable persisted playtime snapshot updated atomically via CAS to avoid lost/torn updates. */
    private final AtomicReference<PlayTime> playTime = new AtomicReference<>();
    /** Monotonic {@link System#nanoTime()} start of the active counted session on this server, or {@code null} if none. */
    private volatile Long sessionStartNanos;
    /** Last scale applied on the main thread ({@code Double.NaN} = unset), avoiding boxing on every tick. */
    private volatile double lastAppliedScale = Double.NaN;
    /** Last local statistic playtime sampled on the main thread when network sync is off. */
    private volatile LocalPlaytimeSample localPlaytimeSample;
    /** Cached client locale updated on main-thread join/locale-change so async PAPI reads never touch Bukkit Player. */
    private volatile String clientLocale;
    /** Tracks whether the player has already reached natural max growth so the reached event fires only on transition. */
    private volatile boolean maxGrowthReached;

    public record LocalPlaytimeSample(long seconds, long sampledNanos) {}

    public PlayerProfile(UUID uuid, Gender initialGender) {
        this.uuid = uuid;
        this.gender = initialGender;
    }

    public Double customScale() {
        return customScale;
    }

    public void setCustomScale(Double scale) {
        this.customScale = scale;
    }

    public boolean hasCustomScale() {
        return customScale != null;
    }

    public void setGender(Gender gender) {
        this.gender = gender;
    }

    public void setTargetGrowthSeconds(long seconds) {
        this.targetGrowthSeconds = seconds;
    }

    public PlayTime playTime() {
        return playTime.get();
    }

    public long totalPlayedSeconds() {
        PlayTime pt = playTime.get();
        return pt != null ? pt.total() : 0L;
    }

    public long lastCheckpointSeconds() {
        PlayTime pt = playTime.get();
        return pt != null ? pt.last() : -1L;
    }

    public long firstJoinSeconds() {
        PlayTime pt = playTime.get();
        return pt != null ? pt.first() : -1L;
    }

    public int sessions() {
        PlayTime pt = playTime.get();
        return pt != null ? pt.sessions() : 0;
    }

    /** Hydrates the playtime snapshot atomically from a loaded/upserted {@link PlayTime} row. */
    public void setPlayTime(PlayTime playTime) {
        this.playTime.set(playTime);
    }

    /** Hydrates the playtime snapshot atomically from individual fields. */
    public void setPlayTime(long total, long last, long first, int sessions) {
        this.playTime.set(new PlayTime(first, last, total, sessions));
    }

    /** Marks the start of an active counted session using a monotonic {@link System#nanoTime()} timestamp. */
    public void startSession(long startNanos) {
        this.sessionStartNanos = startNanos;
    }

    /** Returns the raw {@link System#nanoTime()} start of the active session, or {@code null} if none. */
    public Long sessionStartNanos() {
        return sessionStartNanos;
    }

    /** Clears the active session (e.g. when this server is excluded from playtime counting). */
    public void clearSession() {
        this.sessionStartNanos = null;
    }

    public boolean hasActiveSession() {
        return sessionStartNanos != null;
    }

    /** Whole seconds elapsed in the current active session, immune to wall-clock / NTP jumps and negative nanoTime origins. */
    public long sessionElapsedSeconds(long nowNanos) {
        Long start = sessionStartNanos;
        if (start == null) return 0L;
        long elapsedNanos = nowNanos - start;
        return elapsedNanos > 0L ? elapsedNanos / 1_000_000_000L : 0L;
    }

    /** Atomically advances the persisted baseline after a checkpoint or playtime addition. */
    public void addPersistedPlayTime(long deltaSeconds) {
        if (deltaSeconds <= 0L) return;
        long nowEpoch = java.time.Instant.now().getEpochSecond();
        playTime.updateAndGet(current -> current != null
                ? new PlayTime(current.first(), Math.max(current.last(), nowEpoch), current.total() + deltaSeconds, current.sessions())
                : new PlayTime(nowEpoch, nowEpoch, deltaSeconds, 0));
    }

    /** Atomically raises the persisted baseline to at least {@code minTotalSeconds} (idempotent migration import). */
    public void ensureMinPersistedPlayTime(long minTotalSeconds) {
        if (minTotalSeconds <= 0L) return;
        long nowEpoch = java.time.Instant.now().getEpochSecond();
        playTime.updateAndGet(current -> {
            if (current == null) {
                return new PlayTime(nowEpoch, nowEpoch, minTotalSeconds, 0);
            }
            long merged = Math.max(current.total(), minTotalSeconds);
            if (merged == current.total()) return current;
            return new PlayTime(current.first(), Math.max(current.last(), nowEpoch), merged, current.sessions());
        });
    }

    public Double lastAppliedScale() {
        double v = lastAppliedScale;
        return Double.isFinite(v) ? v : null;
    }

    public void setLastAppliedScale(double scale) {
        this.lastAppliedScale = scale;
    }

    public String clientLocale() {
        return clientLocale;
    }

    public void setClientLocale(String clientLocale) {
        this.clientLocale = clientLocale;
    }

    public boolean maxGrowthReached() {
        return maxGrowthReached;
    }

    public void setMaxGrowthReached(boolean maxGrowthReached) {
        this.maxGrowthReached = maxGrowthReached;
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
