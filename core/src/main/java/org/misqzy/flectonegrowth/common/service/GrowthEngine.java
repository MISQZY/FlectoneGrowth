package org.misqzy.flectonegrowth.common.service;

import com.google.inject.Inject;
import com.google.inject.Singleton;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.OfflineProfile;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.PlayerProfile;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.PlayerLookup;
import org.misqzy.flectonegrowth.common.storage.Storage;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.OptionalDouble;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.DoubleConsumer;

/**
 * Coordinates growth/gender/custom-scale state. Platform-independent: talks only
 * to {@link PlatformPlayer}, {@link Storage}, and {@link NetworkMessenger}.
 */
@Singleton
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

    private volatile EngineState state;

    @Inject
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
        for (PlatformPlayer player : onlinePlayers) {
            PlayerProfile profile = profiles.get(player.uuid());
            if (profile == null) continue;
            if (!s.config().networkSyncEnabled()) {
                profile.sampleLocalPlaytime(player.playedSeconds(), System.nanoTime());
            }
            // Custom-scale players have a fixed height that does not change over time;
            // skip both the block collision scan and redundant attribute updates.
            if (profile.hasCustomScale()) continue;
            if (isAtMaxGrowth(player)) continue;
            if (s.config().pauseWhenBoxedIn() && player.isGrowthBlocked()) continue;
            applyScale(player);
        }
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
            // Build/hydrate a local profile first and publish into ProfileCache only on the main
            // thread after storage read finishes, so tick() and commands never observe a half-loaded profile.
            PlayerProfile loaded = new PlayerProfile(uuid, s.genderRegistry().getDefault());
            String server = serverKey(s.config());

            StoredPlayerData stored = s.storage().loadStoredData(uuid, server);
            StoredPlayerData data = stored != null ? stored : StoredPlayerData.EMPTY;

            loaded.setCustomScale(data.customScale());
            loaded.setGender(s.genderRegistry().resolve(data.genderKey()));
            if (stored != null && data.genderKey() == null) {
                s.storage().setGenderKey(uuid, loaded.gender().key());
            }

            // Never persist a newly generated random growth time if the DB read itself failed.
            s.timeAssigner().loadInto(loaded, stored, stored != null);

            if (s.config().networkSyncEnabled()) {
                PlayTime pt = data.playTime();
                if (s.config().networkIncludeServer()) {
                    boolean alreadyCounting = !isJoin && existing != null && existing.hasActiveSession();
                    if (alreadyCounting) {
                        // Preserve the active reload session's elapsed time without bumping sessions again.
                        if (pt != null) loaded.setPlayTime(pt);
                        else if (existing.playTime() != null) loaded.setPlayTime(existing.playTime());
                        long elapsed = existing.sessionElapsedSeconds(System.nanoTime());
                        loaded.startSession(System.nanoTime() - elapsed * 1_000_000_000L);
                    } else if (isJoin || existing == null || !existing.hasActiveSession()) {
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

            platform.scheduler().runSync(() -> {
                if (!player.isOnline()) return;
                if (!s.config().networkSyncEnabled()) {
                    loaded.sampleLocalPlaytime(player.playedSeconds(), System.nanoTime());
                }
                profiles.put(uuid, loaded);
                applyScale(player);
                if (onLoaded != null) onLoaded.run();
            });
        });
    }

    /**
     * Checkpoints the player's elapsed session playtime, then evicts their cached profile.
     */
    public void unloadPlayer(UUID uuid) {
        EngineState s = this.state;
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
     * Synchronously checkpoints every currently tracked online player's active session playtime.
     * Called from {@code FlectoneGrowthCore#shutdown()} before closing storage so session time
     * is never lost on server stop or plugin disable.
     */
    public void flushAllOnlinePlaytimes() {
        EngineState s = this.state;
        Map<UUID, PlayerProfile> snapshot = profiles.snapshot();
        profiles.clear();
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
        applyScale(player);
    }

    /** Recomputes and applies the effective scale for one loaded online player. Main thread only. */
    public void applyScale(PlatformPlayer player) {
        if (player == null || !player.isOnline()) return;
        EngineState s = this.state;
        PlayerProfile profile = profiles.get(player.uuid());
        if (profile == null) return;

        if (!s.config().networkSyncEnabled()) {
            profile.sampleLocalPlaytime(player.playedSeconds(), System.nanoTime());
        }

        double min = minScale(s.config());
        double max = maxScaleFor(s, profile.gender());
        Double custom = profile.customScale();

        if (custom != null) {
            double clamped = Double.isFinite(custom) ? Math.max(min, Math.min(custom, max)) : min;
            player.applyScale(clamped);
            profile.setLastAppliedScale(clamped);
            return;
        }

        long target = profile.targetGrowthSeconds();
        if (target <= 0) {
            player.applyScale(max);
            profile.setLastAppliedScale(max);
            return;
        }

        double progress = ScaleMath.progress(playedSeconds(s, player, profile), target);
        double computed = ScaleMath.scaleAtProgress(progress, min, max);
        player.applyScale(computed);
        profile.setLastAppliedScale(computed);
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
        double min = minScale();
        double max = maxScaleFor(player);
        OptionalDouble clamped = ScaleMath.clampToRange(scale, min, max);
        if (clamped.isEmpty()) {
            if (onOutOfRange != null) onOutOfRange.run();
            return;
        }
        double finalScale = clamped.getAsDouble();

        UUID uuid = player.uuid();
        PlayerProfile profileAtCallTime = profiles.get(uuid);
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            boolean ok = s.storage().setCustomScale(uuid, finalScale);
            platform.scheduler().runSync(() -> {
                if (ok) {
                    if (profileAtCallTime != null && profiles.get(uuid) == profileAtCallTime) {
                        profileAtCallTime.setCustomScale(finalScale);
                        if (player.isOnline()) applyScale(player);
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
        PlayerProfile profileAtCallTime = profiles.get(uuid);
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            boolean ok = s.storage().removeCustomScale(uuid);
            platform.scheduler().runSync(() -> {
                if (ok) {
                    if (profileAtCallTime != null && profiles.get(uuid) == profileAtCallTime) {
                        profileAtCallTime.setCustomScale(null);
                        if (player.isOnline()) applyScale(player);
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
        if (profileAtCallTime != null && profileAtCallTime.gender().equals(gender)) {
            if (onSuccess != null) onSuccess.run();
            return;
        }
        runSerialized(uuid, () -> {
            EngineState s = this.state;
            boolean ok = s.storage().setGenderKey(uuid, gender.key());
            if (!ok) {
                platform.scheduler().runSync(() -> { if (onFailure != null) onFailure.run(); });
                return;
            }

            double newMax = maxScaleFor(s, gender);
            Double currentCustom = profileAtCallTime != null
                    ? profileAtCallTime.customScale()
                    : s.storage().getCustomScale(uuid);
            boolean scaleClamped = clampCustomScaleForNewGender(s.storage(), uuid, gender, currentCustom, newMax);

            platform.scheduler().runSync(() -> {
                if (profileAtCallTime != null && profiles.get(uuid) == profileAtCallTime) {
                    profileAtCallTime.setGender(gender);
                    if (scaleClamped) profileAtCallTime.setCustomScale(newMax);
                    if (player.isOnline()) applyScale(player);
                }
                messenger.broadcast(SyncMessage.genderSet(uuid, gender.key(), platform.serverId()));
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
        if (secondsToAdd <= 0) return false;
        EngineState s = this.state;
        boolean ok = s.storage().addPlayTime(uuid, serverKey(s.config()), secondsToAdd, Instant.now().getEpochSecond());
        if (ok) {
            PlayerProfile online = profiles.get(uuid);
            if (online != null) online.addPersistedPlayTime(secondsToAdd);
        }
        return ok;
    }

    /** Batch-adds playtime seconds (and optional usernames) for migration, updating any online profiles in memory. */
    public int addPlaytimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid) {
        if (secondsByUuid == null || secondsByUuid.isEmpty()) return 0;
        EngineState s = this.state;
        int written = s.storage().addPlayTimeBatch(
                secondsByUuid,
                namesByUuid != null ? namesByUuid : Map.of(),
                serverKey(s.config()),
                Instant.now().getEpochSecond()
        );
        if (written > 0) {
            for (Map.Entry<UUID, Long> entry : secondsByUuid.entrySet()) {
                Long delta = entry.getValue();
                if (delta == null || delta <= 0L) continue;
                PlayerProfile online = profiles.get(entry.getKey());
                if (online != null) online.addPersistedPlayTime(delta);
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
        return new OfflineProfile(profile.gender(), profile.customScale(), target, played);
    }

    public double effectiveScale(OfflineProfile profile) {
        EngineState s = this.state;
        double min = minScale(s.config());
        double max = maxScaleFor(s, profile.gender());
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
        double current = effectiveScale(profile);
        double max = maxScaleFor(profile.gender());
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

        // Treat incoming plugin messages strictly as cache-invalidation hints and re-read
        // authoritative state from the shared database so a spoofed/unauthenticated packet
        // on Bukkit can never alter a player's scale or gender directly.
        runSerialized(uuid, () -> {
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

            platform.scheduler().runSync(() -> {
                PlayerProfile profile = profiles.get(uuid);
                if (profile == null) return;
                profile.setGender(authoritativeGender);
                profile.setCustomScale(clampedScale);

                PlatformPlayer online = playerLookup.find(uuid);
                if (online != null && online.isOnline()) applyScale(online);
            });
        });
    }

    /**
     * Queues {@code task} onto {@link Scheduler#runAsync} strictly after any previously
     * submitted task for the same {@code uuid}, eliminating out-of-order DB writes and
     * load/mutation races without blocking unrelated players.
     */
    private void runSerialized(UUID uuid, Runnable task) {
        playerQueues.compute(uuid, (id, tail) -> {
            CompletableFuture<Void> prev = tail != null ? tail : CompletableFuture.completedFuture(null);
            CompletableFuture<Void> next = new CompletableFuture<>();
            prev.whenComplete((ignored, err) -> {
                try {
                    platform.scheduler().runAsync(() -> {
                        try {
                            task.run();
                        } finally {
                            next.complete(null);
                            playerQueues.remove(id, next);
                        }
                    });
                } catch (RuntimeException e) {
                    next.complete(null);
                    playerQueues.remove(id, next);
                }
            });
            return next;
        });
    }
}
