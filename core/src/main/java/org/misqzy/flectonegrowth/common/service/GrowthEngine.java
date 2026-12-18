package org.misqzy.flectonegrowth.common.service;

import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.OfflineProfile;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.PlayerProfile;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.event.GrowthEventListener;
import org.misqzy.flectonegrowth.common.event.GrowthEventListener.GenderChangeReason;
import org.misqzy.flectonegrowth.common.event.GrowthEventListener.ScaleChangeReason;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.PlayerLookup;
import org.misqzy.flectonegrowth.common.storage.Storage;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.DoubleConsumer;

/**
 * Coordinates growth/gender/custom-scale state. Platform-independent: talks only
 * to {@link PlatformPlayer}, {@link Storage}, and {@link NetworkMessenger}.
 */
public final class GrowthEngine {

    /** Hard bounds matching Minecraft's {@code minecraft:scale} / {@code generic.scale} attribute. */
    public static final double ABSOLUTE_MIN_SCALE = GenderRegistry.MIN_VALID_SCALE;
    public static final double ABSOLUTE_MAX_SCALE = GenderRegistry.MAX_VALID_SCALE;
    /** Hard bounds for the periodic tick interval (50 ms = 1 tick, up to 1 hour). */
    private static final long MIN_TICK_INTERVAL_MILLIS = 50L;
    private static final long DEFAULT_TICK_INTERVAL_MILLIS = 5_000L;
    private static final long MAX_TICK_INTERVAL_MILLIS = 3_600_000L;

    private record EngineState(
            CoreConfig config,
            Storage storage,
            GenderRegistry genderRegistry,
            GrowthTimeAssigner timeAssigner,
            PlayTimeTracker playTimeTracker
    ) {}

    private final Platform platform;
    private final ProfileCache profiles;
    private final UsernameCache usernames;
    private final NetworkMessenger messenger;
    private final PlayerLookup playerLookup;
    /** Serializes async storage operations per player UUID so concurrent writes/loads never reorder. */
    private final Map<UUID, CompletableFuture<Void>> playerQueues = new ConcurrentHashMap<>();
    /** Coalesces bursty/duplicate incoming sync refreshes per player UUID without dropping trailing updates. */
    private final Set<UUID> syncRefreshInFlight = ConcurrentHashMap.newKeySet();
    private final Set<UUID> syncRefreshDirty = ConcurrentHashMap.newKeySet();

    private volatile EngineState state;
    private volatile GrowthEventListener eventListener = GrowthEventListener.NOOP;

    public GrowthEngine(Platform platform, ProfileCache profiles, UsernameCache usernames, NetworkMessenger messenger,
                         PlayerLookup playerLookup, CoreConfig config, Storage storage, GenderRegistry genderRegistry) {
        this.platform = platform;
        this.profiles = profiles;
        this.usernames = usernames;
        this.messenger = messenger;
        this.playerLookup = playerLookup;
        this.state = new EngineState(
                config,
                storage,
                genderRegistry,
                new GrowthTimeAssigner(config, storage),
                new PlayTimeTracker(storage)
        );

        messenger.onReceive(this::applyIncomingSync);
    }

    public GenderRegistry genderRegistry() {
        return state.genderRegistry();
    }

    /** Registers a platform event listener (e.g. Bukkit event bridge); {@code null} resets to a no-op listener. */
    public void setEventListener(GrowthEventListener listener) {
        this.eventListener = listener != null ? listener : GrowthEventListener.NOOP;
    }

    // -----------------------------------------------------------------------
    // Lifecycle
    // -----------------------------------------------------------------------

    public boolean autoGrowthEnabled() {
        return state.config().autoGrowth();
    }

    public long tickIntervalMillis() {
        double sec = state.config().growthUpdateIntervalSeconds();
        if (!Double.isFinite(sec) || sec <= 0.0) return DEFAULT_TICK_INTERVAL_MILLIS;
        double millis = sec * 1000.0;
        if (!Double.isFinite(millis) || millis >= MAX_TICK_INTERVAL_MILLIS) return MAX_TICK_INTERVAL_MILLIS;
        return Math.max(MIN_TICK_INTERVAL_MILLIS, (long) millis);
    }

    /** Atomically hot-swaps config/storage/gender registry after a reload. */
    public void applyReload(CoreConfig newConfig, Storage newStorage, GenderRegistry newGenderRegistry) {
        EngineState previous = this.state;
        if (newStorage != previous.storage()) usernames.clear();
        this.state = new EngineState(
                newConfig,
                newStorage,
                newGenderRegistry,
                new GrowthTimeAssigner(newConfig, newStorage),
                new PlayTimeTracker(newStorage)
        );
    }

    /** Called once per tick (main thread) with the currently online players. */
    public void tick(List<PlatformPlayer> onlinePlayers) {
        EngineState s = this.state;
        // On hub/lobby servers excluded from synced playtime counting, playtime never advances here.
        if (s.config().networkSyncEnabled() && !s.config().networkIncludeServer()) return;

        long nowNanos = System.nanoTime();
        for (PlatformPlayer player : onlinePlayers) {
            tickPlayerInternal(s, player, nowNanos);
        }
    }

    /**
     * Ticks a single online player on the thread that owns that player's entity
     * (used by Folia's per-entity region scheduler).
     */
    public void tickPlayer(PlatformPlayer player) {
        if (player == null || !player.isOnline()) return;
        EngineState s = this.state;
        if (s.config().networkSyncEnabled() && !s.config().networkIncludeServer()) return;
        tickPlayerInternal(s, player, System.nanoTime());
    }

    private void tickPlayerInternal(EngineState s, PlatformPlayer player, long nowNanos) {
        PlayerProfile profile = profiles.get(player.uuid());
        if (profile == null) return;
        if (!s.config().networkSyncEnabled()) {
            profile.sampleLocalPlaytime(player.playedSeconds(), nowNanos);
        }
        // Custom-scale players have a fixed height that does not change over time;
        // skip both the block collision scan and redundant attribute updates.
        if (profile.hasCustomScale()) return;
        if (isAtMaxGrowth(s, player, profile)) return;
        if (s.config().pauseWhenBoxedIn() && player.isGrowthBlocked()) return;
        applyScaleInternal(s, player, profile, true, ScaleChangeReason.GROWTH_TICK);
    }

    /** Whether {@code uuid}'s profile has finished loading and is currently tracked in memory. */
    public boolean isLoaded(UUID uuid) {
        return uuid != null && profiles.contains(uuid);
    }

    // -----------------------------------------------------------------------
    // Player lifecycle
    // -----------------------------------------------------------------------

    /** Loads a genuinely joining player's persisted state. Calls {@code onLoaded} back on the main thread. */
    public void loadPlayer(PlatformPlayer player, Runnable onLoaded) {
        loadPlayer(player, true, onLoaded);
    }

    /**
     * Loads or refreshes a player's persisted state.
     *
     * @param isJoin {@code true} for a genuine join (records a session in DB when synced),
     *               {@code false} for an in-place reload refresh of an already-online player.
     */
    public void loadPlayer(PlatformPlayer player, boolean isJoin, Runnable onLoaded) {
        UUID uuid = player.uuid();
        String name = player.name();
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            if (!usernames.isCurrent(uuid, name) && s.storage().upsertUsername(uuid, name)) {
                usernames.put(uuid, name);
            }

            PlayerProfile existing = profiles.get(uuid);
            String server = serverKey(s.config());

            StoredPlayerData stored = s.storage().loadStoredData(uuid, server);
            // Transient DB failure during an in-place reload must not wipe a valid online profile.
            if (!isJoin && stored == null && existing != null) {
                platform.scheduler().runForPlayer(uuid, () -> {
                    if (player.isOnline() && profiles.contains(uuid)) applyScale(player, ScaleChangeReason.RELOAD);
                    if (onLoaded != null) onLoaded.run();
                });
                return;
            }

            // Build/hydrate a local profile first and publish into ProfileCache only on the main
            // thread after storage read finishes, so tick() and commands never observe a half-loaded profile.
            PlayerProfile loaded = new PlayerProfile(uuid, s.genderRegistry().getDefault());
            StoredPlayerData data = stored != null ? stored : StoredPlayerData.EMPTY;

            loaded.setCustomScale(data.customScale());
            loaded.setGender(s.genderRegistry().resolve(data.genderKey()));
            if (stored != null && data.genderKey() == null) {
                s.storage().setGenderKey(uuid, loaded.gender().key());
            }

            // Never persist a newly generated random growth time if the DB read itself failed.
            s.timeAssigner().loadInto(loaded, stored, stored != null);

            if (existing != null) {
                if (existing.clientLocale() != null) loaded.setClientLocale(existing.clientLocale());
                if (!isJoin) {
                    loaded.setMaxGrowthReached(existing.maxGrowthReached());
                    Double prevApplied = existing.lastAppliedScale();
                    if (prevApplied != null) loaded.setLastAppliedScale(prevApplied);
                }
            }

            if (s.config().networkSyncEnabled()) {
                PlayTime pt = data.playTime();
                if (s.config().networkIncludeServer()) {
                    Long existingStart = (!isJoin && existing != null) ? existing.sessionStartNanos() : null;
                    if (existingStart != null) {
                        // Preserve the active reload session's exact start without bumping sessions again.
                        if (pt != null) loaded.setPlayTime(pt);
                        else if (existing.playTime() != null) loaded.setPlayTime(existing.playTime());
                        loaded.startSession(existingStart);
                    } else {
                        long now = Instant.now().getEpochSecond();
                        if (s.playTimeTracker().recordJoin(uuid, server, now)) {
                            pt = pt == null ? new PlayTime(now, now, 0L, 1)
                                    : new PlayTime(pt.first(), Math.max(pt.last(), now), pt.total(), pt.sessions() + 1);
                            loaded.startSession(System.nanoTime());
                        }
                        if (pt != null) loaded.setPlayTime(pt);
                    }
                } else {
                    loaded.clearSession();
                    if (pt != null) loaded.setPlayTime(pt);
                }
            } else {
                loaded.clearSession();
            }

            platform.scheduler().runForPlayer(uuid, () -> {
                if (!player.isOnline()) return;
                String locale = player.locale();
                if (locale != null && !locale.isBlank()) {
                    loaded.setClientLocale(locale);
                }
                if (!s.config().networkSyncEnabled()) {
                    loaded.sampleLocalPlaytime(player.playedSeconds(), System.nanoTime());
                }
                profiles.put(uuid, loaded);
                applyScale(player, isJoin ? ScaleChangeReason.LOAD : ScaleChangeReason.RELOAD);
                if (onLoaded != null) onLoaded.run();
            });
        });
    }

    /** Updates the cached client locale for an already-loaded player (main thread). */
    public void updateClientLocale(UUID uuid, String locale) {
        if (uuid == null || locale == null || locale.isBlank()) return;
        PlayerProfile profile = profiles.get(uuid);
        if (profile != null) profile.setClientLocale(locale);
    }

    /** Thread-safe read of the last observed client locale for an online player, or {@code null}. */
    public String clientLocaleOf(UUID uuid) {
        if (uuid == null) return null;
        PlayerProfile profile = profiles.get(uuid);
        return profile != null ? profile.clientLocale() : null;
    }

    /**
     * Checkpoints the player's elapsed session playtime, then evicts their cached profile.
     */
    public void unloadPlayer(UUID uuid) {
        if (uuid == null) return;
        EngineState s = this.state;
        syncRefreshInFlight.remove(uuid);
        syncRefreshDirty.remove(uuid);
        PlayerProfile profile = profiles.remove(uuid);
        if (!s.config().networkSyncEnabled() || !s.config().networkIncludeServer()) return;
        if (profile == null || !profile.hasActiveSession()) return;

        long delta = profile.sessionElapsedSeconds(System.nanoTime());
        profile.clearSession();
        long now = Instant.now().getEpochSecond();
        PlayTimeTracker tracker = s.playTimeTracker();
        String server = serverKey(s.config());
        runSerialized(uuid, () -> tracker.checkpoint(uuid, server, delta, now));
    }

    /**
     * Synchronously checkpoints every active online session into the current
     * {@code (storage, serverKey)} and clears their active session markers without
     * evicting profiles. Called before a reload swaps storage or server-bucket config.
     */
    public void checkpointActiveSessions() {
        EngineState s = this.state;
        if (!s.config().networkSyncEnabled() || !s.config().networkIncludeServer()) return;

        long nowEpoch = Instant.now().getEpochSecond();
        long nowNanos = System.nanoTime();
        String server = serverKey(s.config());
        Storage storage = s.storage();
        for (Map.Entry<UUID, PlayerProfile> entry : profiles.snapshot().entrySet()) {
            PlayerProfile profile = entry.getValue();
            if (!profile.hasActiveSession()) continue;
            long delta = profile.sessionElapsedSeconds(nowNanos);
            profile.clearSession();
            if (storage.checkpointPlayTime(entry.getKey(), server, delta, nowEpoch) && delta > 0L) {
                profile.addPersistedPlayTime(delta);
            }
        }
    }

    /**
     * Synchronously checkpoints every currently tracked online player's active session playtime.
     * Called from {@code FlectoneGrowthCore#shutdown()} before closing storage so session time
     * is never lost on server stop or plugin disable.
     */
    public void flushAllOnlinePlaytimes() {
        EngineState s = this.state;
        Map<UUID, PlayerProfile> snapshot = profiles.snapshot();
        profiles.clear();
        syncRefreshInFlight.clear();
        syncRefreshDirty.clear();
        if (!s.config().networkSyncEnabled() || !s.config().networkIncludeServer()) return;

        long nowEpoch = Instant.now().getEpochSecond();
        long nowNanos = System.nanoTime();
        String server = serverKey(s.config());
        PlayTimeTracker tracker = s.playTimeTracker();
        for (Map.Entry<UUID, PlayerProfile> entry : snapshot.entrySet()) {
            PlayerProfile profile = entry.getValue();
            if (!profile.hasActiveSession()) continue;
            long delta = profile.sessionElapsedSeconds(nowNanos);
            profile.clearSession();
            tracker.checkpoint(entry.getKey(), server, delta, nowEpoch);
        }
    }

    /**
     * Awaits completion of all currently queued per-player async storage operations up to {@code timeout},
     * preventing {@code Storage#close()} from racing with in-flight quit checkpoints or mutations.
     */
    public void drainPending(Duration timeout) {
        if (playerQueues.isEmpty()) return;
        CompletableFuture<?>[] pending = playerQueues.values().toArray(CompletableFuture[]::new);
        if (pending.length == 0) return;
        long millis = timeout != null ? Math.max(0L, timeout.toMillis()) : 5_000L;
        try {
            CompletableFuture.allOf(pending).get(millis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            platform.logger().warning("Timed out after " + millis + "ms waiting for "
                    + pending.length + " pending storage task(s) to finish.");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException ignored) {
            // Individual tasks already logged their own errors before completing.
        }
    }

    // -----------------------------------------------------------------------
    // Scale
    // -----------------------------------------------------------------------

    public double minScale() {
        return minScale(state.config());
    }

    private static double minScale(CoreConfig cfg) {
        double rawMin = Double.isFinite(cfg.minScale()) ? cfg.minScale() : 0.3;
        double rawMax = Double.isFinite(cfg.maxScale()) ? cfg.maxScale() : 1.0;
        double min = Math.min(rawMin, rawMax);
        return Math.max(ABSOLUTE_MIN_SCALE, Math.min(ABSOLUTE_MAX_SCALE, min));
    }

    /** The scale a player is actually at right now - their custom/growth-derived attribute value if set, else {@link #minScale()}. */
    public double effectiveScale(PlatformPlayer player) {
        Double scale = player.currentScale();
        return scale != null ? scale : minScale();
    }

    public double maxScaleFor(PlatformPlayer player) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        return maxScaleFor(s, profile != null ? profile.gender() : s.genderRegistry().getDefault());
    }

    public double maxScaleFor(Gender gender) {
        return maxScaleFor(state, gender);
    }

    private static double maxScaleFor(EngineState s, Gender gender) {
        double raw = s.genderRegistry().getMaxScaleFor(gender);
        double min = minScale(s.config());
        if (!Double.isFinite(raw) || raw < min) return min;
        return Math.min(ABSOLUTE_MAX_SCALE, raw);
    }

    public Gender genderOf(PlatformPlayer player) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        return profile != null ? profile.gender() : s.genderRegistry().getDefault();
    }

    private long playedSeconds(EngineState s, PlatformPlayer player, PlayerProfile profile) {
        if (!s.config().networkSyncEnabled()) return player.playedSeconds();
        if (profile == null) return 0L;
        if (!s.config().networkIncludeServer() || !profile.hasActiveSession()) return profile.totalPlayedSeconds();
        return profile.totalPlayedSeconds() + profile.sessionElapsedSeconds(System.nanoTime());
    }

    private String serverKey(CoreConfig cfg) {
        return cfg.networkPerServer() ? platform.serverId() : "";
    }

    public boolean isAtMaxGrowth(PlatformPlayer player) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        return isAtMaxGrowth(s, player, profile);
    }

    private boolean isAtMaxGrowth(EngineState s, PlatformPlayer player, PlayerProfile profile) {
        if (profile == null || profile.hasCustomScale()) return false;

        Double scale = player.currentScale();
        if (scale == null) return false;

        double max = maxScaleFor(s, profile.gender());
        long target = profile.targetGrowthSeconds();
        if (target <= 0) return scale >= max;

        double progress = ScaleMath.progress(playedSeconds(s, player, profile), target);
        return scale >= max && progress >= 1.0;
    }

    public long secondsUntilFullGrowth(PlatformPlayer player) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        if (profile != null && profile.hasCustomScale()) return 0L;
        long target = (profile != null && profile.targetGrowthSeconds() >= 0)
                ? profile.targetGrowthSeconds()
                : s.config().growTimeSeconds();
        return ScaleMath.secondsRemaining(playedSeconds(s, player, profile), target);
    }

    /** Progress toward this player's natural growth target, in {@code [0.0, 1.0]}. Custom-scale players read as 1.0. */
    public double growthProgress(PlatformPlayer player) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        if (profile == null) return 0.0;
        if (profile.hasCustomScale()) return 1.0;

        long target = profile.targetGrowthSeconds();
        if (target <= 0) return 1.0;

        return ScaleMath.progress(playedSeconds(s, player, profile), target);
    }

    public boolean hasCustomScale(PlatformPlayer player) {
        PlayerProfile profile = profiles.get(player.uuid());
        return profile != null && profile.hasCustomScale();
    }

    /** Reapplies scale only if {@code player} is online and already loaded (safe for delayed respawn tasks). */
    public void reapplyIfLoaded(PlatformPlayer player) {
        if (player == null || !player.isOnline()) return;
        if (!profiles.contains(player.uuid())) return;
        applyScale(player, ScaleChangeReason.RESPAWN);
    }

    /** Recomputes and applies the effective scale for one loaded online player. Main thread only. */
    public void applyScale(PlatformPlayer player) {
        applyScale(player, ScaleChangeReason.RELOAD);
    }

    private void applyScale(PlatformPlayer player, ScaleChangeReason reason) {
        if (player == null || !player.isOnline()) return;
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        if (profile == null) return;
        applyScaleInternal(s, player, profile, false, reason);
    }

    private void applyScaleInternal(EngineState s, PlatformPlayer player, PlayerProfile profile,
                                    boolean alreadySampled, ScaleChangeReason reason) {
        if (!alreadySampled && !s.config().networkSyncEnabled()) {
            profile.sampleLocalPlaytime(player.playedSeconds(), System.nanoTime());
        }

        Double prevScale = profile.lastAppliedScale();
        if (prevScale == null) prevScale = player.currentScale();

        double min = minScale(s.config());
        double max = maxScaleFor(s, profile.gender());
        Double custom = profile.customScale();

        double computed;
        boolean nowAtMax = false;
        if (custom != null) {
            computed = Double.isFinite(custom) ? Math.max(min, Math.min(custom, max)) : min;
        } else {
            long target = profile.targetGrowthSeconds();
            if (target <= 0) {
                computed = max;
                nowAtMax = true;
            } else {
                double progress = ScaleMath.progress(playedSeconds(s, player, profile), target);
                computed = ScaleMath.scaleAtProgress(progress, min, max);
                nowAtMax = progress >= 1.0 && computed >= max - 1e-9;
            }
        }

        player.applyScale(computed);
        profile.setLastAppliedScale(computed);

        if (prevScale != null && Double.isFinite(prevScale) && Math.abs(computed - prevScale) > 1e-6) {
            fireScaleChanged(player, prevScale, computed, reason);
        }

        if (reason == ScaleChangeReason.LOAD) {
            profile.setMaxGrowthReached(nowAtMax);
        } else if (nowAtMax) {
            if (!profile.maxGrowthReached()) {
                profile.setMaxGrowthReached(true);
                fireMaxGrowthReached(player, profile.gender(), computed);
            }
        } else if (profile.maxGrowthReached()) {
            profile.setMaxGrowthReached(false);
        }
    }

    private void fireScaleChanged(PlatformPlayer player, double previousScale, double newScale, ScaleChangeReason reason) {
        try {
            eventListener.onScaleChanged(player, previousScale, newScale, reason);
        } catch (RuntimeException e) {
            PluginLog.warn(platform.logger(), "GrowthEventListener.onScaleChanged", e);
        }
    }

    private void fireGenderChanged(PlatformPlayer player, Gender previousGender, Gender newGender, GenderChangeReason reason) {
        try {
            eventListener.onGenderChanged(player, previousGender, newGender, reason);
        } catch (RuntimeException e) {
            PluginLog.warn(platform.logger(), "GrowthEventListener.onGenderChanged", e);
        }
    }

    private void fireMaxGrowthReached(PlatformPlayer player, Gender gender, double finalScale) {
        try {
            eventListener.onMaxGrowthReached(player, gender, finalScale);
        } catch (RuntimeException e) {
            PluginLog.warn(platform.logger(), "GrowthEventListener.onMaxGrowthReached", e);
        }
    }

    /** Re-derives every already-online player's cached state from the reloaded config/storage. */
    public void refreshAfterReload(List<PlatformPlayer> onlinePlayers) {
        for (PlatformPlayer player : onlinePlayers) loadPlayer(player, false, null);
    }

    public void setCustomScale(PlatformPlayer player, double scale, DoubleConsumer onSuccess, Runnable onFailure) {
        setCustomScale(player, scale, onSuccess, onFailure, onFailure);
    }

    /**
     * Sets a custom scale, distinguishing out-of-range input from a storage persistence failure.
     */
    public void setCustomScale(PlatformPlayer player, double scale, DoubleConsumer onSuccess,
                               Runnable onOutOfRange, Runnable onStorageFailure) {
        EngineState snapshot = this.state;
        UUID uuid = player.uuid();
        PlayerProfile cached = profiles.get(uuid);
        double min = minScale(snapshot.config());
        double max = maxScaleFor(snapshot, cached != null ? cached.gender() : snapshot.genderRegistry().getDefault());
        OptionalDouble initialClamped = ScaleMath.clampToRange(scale, min, max);
        if (initialClamped.isEmpty()) {
            if (onOutOfRange != null) onOutOfRange.run();
            return;
        }

        runSerialized(uuid, () -> {
            EngineState s = this.state;
            Gender authoritativeGender = s.genderRegistry().resolve(s.storage().getGenderKey(uuid));
            double curMin = minScale(s.config());
            double curMax = maxScaleFor(s, authoritativeGender);
            OptionalDouble validated = ScaleMath.clampToRange(scale, curMin, curMax);
            if (validated.isEmpty()) {
                platform.scheduler().runForPlayer(uuid, () -> { if (onOutOfRange != null) onOutOfRange.run(); });
                return;
            }
            double finalScale = validated.getAsDouble();
            boolean ok = s.storage().setCustomScale(uuid, finalScale);
            platform.scheduler().runForPlayer(uuid, () -> {
                if (ok) {
                    PlayerProfile live = profiles.get(uuid);
                    if (live != null) {
                        live.setCustomScale(finalScale);
                        if (player.isOnline()) applyScale(player, ScaleChangeReason.CUSTOM_SET);
                    }
                    messenger.broadcast(SyncMessage.scaleSet(uuid, finalScale, platform.serverId()));
                    if (onSuccess != null) onSuccess.accept(finalScale);
                } else if (onStorageFailure != null) {
                    onStorageFailure.run();
                }
            });
        });
    }

    public void removeCustomScale(PlatformPlayer player, Runnable onSuccess, Runnable onFailure) {
        UUID uuid = player.uuid();
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            boolean ok = s.storage().removeCustomScale(uuid);
            platform.scheduler().runForPlayer(uuid, () -> {
                if (ok) {
                    PlayerProfile live = profiles.get(uuid);
                    if (live != null) {
                        live.setCustomScale(null);
                        if (player.isOnline()) applyScale(player, ScaleChangeReason.CUSTOM_REMOVED);
                    }
                    messenger.broadcast(SyncMessage.scaleRemoved(uuid, platform.serverId()));
                    if (onSuccess != null) onSuccess.run();
                } else if (onFailure != null) {
                    onFailure.run();
                }
            });
        });
    }

    // -----------------------------------------------------------------------
    // Gender
    // -----------------------------------------------------------------------

    public void setGender(PlatformPlayer player, Gender gender, Runnable onSuccess, Runnable onFailure) {
        UUID uuid = player.uuid();
        PlayerProfile profileAtCallTime = profiles.get(uuid);
        if (profileAtCallTime != null
                && !playerQueues.containsKey(uuid)
                && profileAtCallTime.gender().equals(gender)) {
            if (onSuccess != null) onSuccess.run();
            return;
        }
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            Gender resolved = s.genderRegistry().resolve(gender.key());
            boolean ok = s.storage().setGenderKey(uuid, resolved.key());
            if (!ok) {
                platform.scheduler().runForPlayer(uuid, () -> { if (onFailure != null) onFailure.run(); });
                return;
            }

            double newMax = maxScaleFor(s, resolved);
            Double currentCustom = s.storage().getCustomScale(uuid);
            boolean scaleClamped = clampCustomScaleForNewGender(s.storage(), uuid, resolved, currentCustom, newMax);

            platform.scheduler().runForPlayer(uuid, () -> {
                PlayerProfile live = profiles.get(uuid);
                if (live != null) {
                    Gender previousGender = live.gender();
                    live.setGender(resolved);
                    if (scaleClamped) live.setCustomScale(newMax);
                    if (player.isOnline()) {
                        if (!previousGender.equals(resolved)) {
                            fireGenderChanged(player, previousGender, resolved, GenderChangeReason.COMMAND);
                        }
                        applyScale(player, ScaleChangeReason.GENDER_CHANGE);
                    }
                }
                messenger.broadcast(SyncMessage.genderSet(uuid, resolved.key(), platform.serverId()));
                if (scaleClamped) {
                    messenger.broadcast(SyncMessage.scaleSet(uuid, newMax, platform.serverId()));
                }
                if (onSuccess != null) onSuccess.run();
            });
        });
    }

    private boolean clampCustomScaleForNewGender(Storage storage, UUID uuid, Gender gender, Double currentCustom, double newMax) {
        if (currentCustom == null || currentCustom <= newMax) return false;

        boolean persisted = storage.setCustomScale(uuid, newMax);
        if (!persisted) {
            platform.logger().warning("Gender " + gender.key() + " saved for " + uuid + ", but lowering the custom scale "
                    + currentCustom + " to the new max " + newMax + " failed to save; the stored scale exceeds the cap until it is re-set.");
        }
        return persisted;
    }

    // -----------------------------------------------------------------------
    // Offline lookups & playtime migration
    // -----------------------------------------------------------------------

    public UUID resolveUuidByUsername(String username) {
        UUID cached = usernames.findUuid(username);
        return cached != null ? cached : state.storage().findUuidByUsername(username);
    }

    public OfflineProfile loadOffline(UUID uuid) {
        EngineState s = this.state;
        if (uuid == null) {
            return new OfflineProfile(s.genderRegistry().getDefault(), null, s.config().growTimeSeconds(), 0L);
        }
        StoredPlayerData stored = s.storage().loadStoredData(uuid, serverKey(s.config()));
        if (stored == null) stored = StoredPlayerData.EMPTY;

        Gender gender = s.genderRegistry().resolve(stored.genderKey());
        Double customScale = stored.customScale();

        long targetGrowthSeconds = s.config().growTimeSeconds();
        if (s.config().isRangeMode() && stored.growthSeconds() != null) targetGrowthSeconds = stored.growthSeconds();

        long playedSeconds = 0L;
        if (s.config().networkSyncEnabled() && stored.playTime() != null) playedSeconds = stored.playTime().total();

        return new OfflineProfile(gender, customScale, targetGrowthSeconds, playedSeconds);
    }

    public boolean addPlaytimeSeconds(UUID uuid, long secondsToAdd) {
        if (uuid == null || secondsToAdd <= 0) return false;
        EngineState s = this.state;
        boolean ok = s.storage().addPlayTime(uuid, serverKey(s.config()), secondsToAdd, Instant.now().getEpochSecond());
        if (ok) {
            PlayerProfile online = profiles.get(uuid);
            if (online != null) online.addPersistedPlayTime(secondsToAdd);
        }
        return ok;
    }

    /**
     * Idempotently imports playtime totals (and optional usernames) for migration,
     * setting each stored total to {@code max(existing, importedSeconds)} and
     * raising any online profiles' persisted baselines accordingly.
     */
    public int mergePlaytimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid) {
        if (secondsByUuid == null || secondsByUuid.isEmpty()) return 0;
        EngineState s = this.state;
        int written = s.storage().mergePlayTimeBatch(
                secondsByUuid,
                namesByUuid != null ? namesByUuid : Map.of(),
                serverKey(s.config()),
                Instant.now().getEpochSecond()
        );
        if (written > 0) {
            for (Map.Entry<UUID, Long> entry : secondsByUuid.entrySet()) {
                Long imported = entry.getValue();
                if (imported == null || imported <= 0L) continue;
                PlayerProfile online = profiles.get(entry.getKey());
                if (online != null) online.ensureMinPersistedPlayTime(imported);
            }
        }
        return written;
    }

    /**
     * Thread-safe snapshot of an online player's current growth state, read purely
     * from in-memory volatile fields without touching Bukkit/NMS attributes or statistics.
     * Returns {@code null} if the player is not currently tracked in {@link ProfileCache}.
     */
    public OfflineProfile snapshotOnline(UUID uuid) {
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(uuid);
        if (profile == null) return null;
        long nowNanos = System.nanoTime();
        long played;
        if (s.config().networkSyncEnabled()) {
            played = s.config().networkIncludeServer() && profile.hasActiveSession()
                    ? profile.totalPlayedSeconds() + profile.sessionElapsedSeconds(nowNanos)
                    : profile.totalPlayedSeconds();
        } else {
            played = profile.estimatedLocalPlaytimeSeconds(nowNanos);
        }
        long target = profile.targetGrowthSeconds() >= 0 ? profile.targetGrowthSeconds() : s.config().growTimeSeconds();
        return new OfflineProfile(profile.gender(), profile.customScale(), target, played, profile.lastAppliedScale());
    }

    public double effectiveScale(OfflineProfile profile) {
        EngineState s = this.state;
        double min = minScale(s.config());
        double max = maxScaleFor(s, profile.gender());
        if (profile.appliedScale() != null && Double.isFinite(profile.appliedScale())) {
            return Math.max(min, Math.min(profile.appliedScale(), max));
        }
        if (profile.hasCustomScale()) {
            double custom = profile.customScale();
            return Double.isFinite(custom) ? Math.max(min, Math.min(custom, max)) : min;
        }
        if (profile.targetGrowthSeconds() <= 0) return max;
        return ScaleMath.scaleAtProgress(growthProgress(profile), min, max);
    }

    public double growthProgress(OfflineProfile profile) {
        if (profile.hasCustomScale() || profile.targetGrowthSeconds() <= 0) return 1.0;
        return ScaleMath.progress(profile.playedSeconds(), profile.targetGrowthSeconds());
    }

    public long secondsUntilFullGrowth(OfflineProfile profile) {
        if (profile.hasCustomScale()) return 0L;
        return ScaleMath.secondsRemaining(profile.playedSeconds(), profile.targetGrowthSeconds());
    }

    public boolean isAtMaxGrowth(OfflineProfile profile) {
        if (profile.hasCustomScale()) return false;
        EngineState s = this.state;
        double current = effectiveScale(profile);
        double max = maxScaleFor(s, profile.gender());
        if (profile.targetGrowthSeconds() <= 0) return current >= max;
        return current >= max && growthProgress(profile) >= 1.0;
    }

    // -----------------------------------------------------------------------
    // Network sync (incoming)
    // -----------------------------------------------------------------------

    private void applyIncomingSync(SyncMessage message) {
        if (platform.serverId().equals(message.sourceServerId())) return; // echo guard
        UUID uuid = message.playerUuid();
        if (!profiles.contains(uuid)) return; // player not online on this server, nothing to refresh

        // Lossless per-UUID coalescing: if a refresh is already queued/running (e.g. gender+scale
        // pair or a burst of frames), mark dirty so at most one trailing refresh runs after it.
        if (!syncRefreshInFlight.add(uuid)) {
            syncRefreshDirty.add(uuid);
            return;
        }
        scheduleSyncRefresh(uuid);
    }

    private void scheduleSyncRefresh(UUID uuid) {
        // Treat incoming plugin messages strictly as cache-invalidation hints and re-read
        // authoritative state from the shared database so a spoofed/unauthenticated packet
        // on Bukkit can never alter a player's scale or gender directly.
        runSerialized(uuid, () -> {
            try {
                if (!profiles.contains(uuid)) return;
                EngineState s = this.state;
                StoredPlayerData stored = s.storage().loadStoredData(uuid, serverKey(s.config()));
                if (stored == null) return; // transient DB error - leave current state intact

                Gender authoritativeGender = s.genderRegistry().resolve(stored.genderKey());
                Double authoritativeScale = stored.customScale();
                double min = minScale(s.config());
                double max = maxScaleFor(s, authoritativeGender);
                Double clampedScale = (authoritativeScale != null && Double.isFinite(authoritativeScale))
                        ? Math.max(min, Math.min(authoritativeScale, max))
                        : null;

                platform.scheduler().runForPlayer(uuid, () -> {
                    PlayerProfile profile = profiles.get(uuid);
                    if (profile == null) return;
                    Gender previousGender = profile.gender();
                    profile.setGender(authoritativeGender);
                    profile.setCustomScale(clampedScale);

                    PlatformPlayer online = playerLookup.find(uuid);
                    if (online != null && online.isOnline()) {
                        if (!previousGender.equals(authoritativeGender)) {
                            fireGenderChanged(online, previousGender, authoritativeGender, GenderChangeReason.NETWORK_SYNC);
                        }
                        applyScale(online, ScaleChangeReason.NETWORK_SYNC);
                    }
                });
            } finally {
                if (syncRefreshDirty.remove(uuid) && profiles.contains(uuid)) {
                    scheduleSyncRefresh(uuid);
                } else {
                    syncRefreshInFlight.remove(uuid);
                    // Handle race where dirty was set right before remove(uuid) above.
                    if (syncRefreshDirty.remove(uuid) && profiles.contains(uuid) && syncRefreshInFlight.add(uuid)) {
                        scheduleSyncRefresh(uuid);
                    }
                }
            }
        });
    }

    /**
     * Queues {@code task} onto {@link Scheduler#runAsync} strictly after any previously
     * submitted task for the same {@code uuid}, eliminating out-of-order DB writes and
     * load/mutation races without blocking unrelated players.
     */
    private void runSerialized(UUID uuid, Runnable task) {
        CompletableFuture<Void> next = new CompletableFuture<>();
        @SuppressWarnings("unchecked")
        CompletableFuture<Void>[] prevHolder = new CompletableFuture[1];
        playerQueues.compute(uuid, (id, tail) -> {
            prevHolder[0] = tail != null ? tail : CompletableFuture.completedFuture(null);
            return next;
        });

        // Attach continuation OUTSIDE playerQueues.compute() so an already-completed prev
        // never executes runAsync or playerQueues.remove() recursively under the CHM bin lock.
        prevHolder[0].whenComplete((ignored, err) -> {
            try {
                platform.scheduler().runAsync(() -> {
                    try {
                        task.run();
                    } finally {
                        next.complete(null);
                        playerQueues.remove(uuid, next);
                    }
                });
            } catch (RuntimeException e) {
                next.complete(null);
                playerQueues.remove(uuid, next);
            }
        });
    }
}
