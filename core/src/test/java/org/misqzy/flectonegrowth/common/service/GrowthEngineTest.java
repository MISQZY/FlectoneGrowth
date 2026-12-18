package org.misqzy.flectonegrowth.common.service;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.config.MapConfigView;
import org.misqzy.flectonegrowth.common.config.YamlConfigView;
import org.yaml.snakeyaml.Yaml;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.OfflineProfile;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.storage.Storage;
import org.misqzy.flectonegrowth.common.storage.StorageType;
import org.misqzy.flectonegrowth.common.storage.YamlStorage;

import java.io.File;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GrowthEngineTest {

    @TempDir Path tmp;

    private static final Scheduler IMMEDIATE = new Scheduler() {
        @Override public void runAsync(Runnable task) { task.run(); }
        @Override public void runSync(Runnable task) { task.run(); }
        @Override public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) { return () -> {}; }
    };

    private static final class FakePlayer implements PlatformPlayer {
        final UUID id;
        final String name;
        boolean online = true;
        double scale = 0.3;
        long playedSeconds = 0L;
        int blockChecks = 0;

        FakePlayer(UUID id, String name) { this.id = id; this.name = name; }

        @Override public UUID uuid() { return id; }
        @Override public String name() { return name; }
        @Override public boolean isOnline() { return online; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public void sendMessage(Component component) {}
        @Override public long playedSeconds() { return playedSeconds; }
        @Override public Double currentScale() { return scale; }
        @Override public void applyScale(double scale) { this.scale = scale; }
        @Override public boolean isGrowthBlocked() { blockChecks++; return false; }
    }

    private static CoreConfig yamlConfig(String yaml) {
        return new CoreConfig(new YamlConfigView(new Yaml().load(yaml)));
    }

    private Platform platform(String serverId) {
        Logger log = Logger.getLogger("growth-engine-test");
        File dir = tmp.toFile();
        return new Platform() {
            @Override public String name() { return "Test"; }
            @Override public File dataFolder() { return dir; }
            @Override public Logger logger() { return log; }
            @Override public Scheduler scheduler() { return IMMEDIATE; }
            @Override public String serverId() { return serverId; }
        };
    }

    @Test
    void quitCheckpointsOnlySessionDeltaAndNeverDoublesPlaytime() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
        assertTrue(storage.initialize());

        UUID uuid = UUID.randomUUID();
        // Seed 600s of prior playtime.
        assertTrue(storage.addPlayTime(uuid, "", 600L, 1_000L));

        CoreConfig config = yamlConfig("""
                network:
                  sync-enabled: true
                  include-server: true
                  per-server: false
                scale:
                  min: 0.3
                  max: 1.0
                growth:
                  time-minutes: 60
                """);
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        ProfileCache profiles = new ProfileCache();
        FakePlayer player = new FakePlayer(uuid, "Alex");

        GrowthEngine engine = new GrowthEngine(platform("srv-1"), profiles, new UsernameCache(),
                NetworkMessenger.DISABLED, id -> id.equals(uuid) ? player : null, config, storage, genders);

        // Simulate 5 rapid join/quit cycles: previously total doubled every quit (600 -> 1200 -> 2400 -> ... -> 19200).
        for (int i = 0; i < 5; i++) {
            engine.loadPlayer(player, null);
            engine.unloadPlayer(uuid);
        }

        PlayTime pt = storage.getPlayTime(uuid, "");
        assertNotNull(pt);
        assertTrue(pt.total() >= 600L && pt.total() < 610L,
                "Expected ~600s after rapid relogs, got " + pt.total() + "s (exponential doubling bug!)");
    }

    @Test
    void applyScaleAndRespawnNeverCreateGhostProfilesForUnloadedPlayers() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
        assertTrue(storage.initialize());

        CoreConfig config = yamlConfig("scale:\n  min: 0.3\n  max: 1.0\n");
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        ProfileCache profiles = new ProfileCache();
        FakePlayer player = new FakePlayer(UUID.randomUUID(), "Ghost");

        GrowthEngine engine = new GrowthEngine(platform("srv-1"), profiles, new UsernameCache(),
                NetworkMessenger.DISABLED, id -> null, config, storage, genders);

        engine.applyScale(player);
        engine.reapplyIfLoaded(player);
        assertFalse(engine.isLoaded(player.uuid()));
        assertNull(profiles.get(player.uuid()));
    }

    @Test
    void incomingSyncReReadsAuthoritativeDatabaseInsteadOfTrustingPacketValues() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
        assertTrue(storage.initialize());

        UUID uuid = UUID.randomUUID();
        assertTrue(storage.upsertUsername(uuid, "Victim"));
        assertTrue(storage.setCustomScale(uuid, 0.75));

        AtomicReference<Consumer<SyncMessage>> receiver = new AtomicReference<>();
        NetworkMessenger fakeMessenger = new NetworkMessenger() {
            @Override public void broadcast(SyncMessage message) {}
            @Override public void onReceive(Consumer<SyncMessage> handler) { receiver.set(handler); }
        };

        CoreConfig config = yamlConfig("scale:\n  min: 0.3\n  max: 1.0\n");
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        FakePlayer victim = new FakePlayer(uuid, "Victim");

        GrowthEngine engine = new GrowthEngine(platform("srv-1"), new ProfileCache(), new UsernameCache(),
                fakeMessenger, id -> id.equals(uuid) ? victim : null, config, storage, genders);

        engine.loadPlayer(victim, null);
        assertEquals(0.75, victim.scale, 1e-6);

        // Attacker sends a forged packet claiming scale = 1.0, while authoritative DB still holds 0.75.
        receiver.get().accept(SyncMessage.scaleSet(uuid, 1.0, "evil-client"));
        assertEquals(0.75, victim.scale, 1e-6);

        // Legitimate sibling server updates DB to 0.60 and sends invalidation hint -> local server picks up 0.60.
        assertTrue(storage.setCustomScale(uuid, 0.60));
        receiver.get().accept(SyncMessage.scaleSet(uuid, 0.60, "srv-2"));
        assertEquals(0.60, victim.scale, 1e-6);
    }

    @Test
    void transientDbReadFailureDoesNotOverwritePersistedGrowthTime() {
        AtomicInteger writeGrowthTimeCalls = new AtomicInteger();
        Storage failingReadStorage = new Storage() {
            @Override public boolean initialize() { return true; }
            @Override public void close() {}
            @Override public boolean testConnection() { return true; }
            @Override public StorageType type() { return StorageType.MYSQL; }
            @Override public StoredPlayerData loadStoredData(UUID uuid, String server) { return null; } // transient read failure
            @Override public Double getCustomScale(UUID uuid) { return null; }
            @Override public boolean setCustomScale(UUID uuid, double scale) { return true; }
            @Override public boolean removeCustomScale(UUID uuid) { return true; }
            @Override public String getGenderKey(UUID uuid) { return null; }
            @Override public boolean setGenderKey(UUID uuid, String genderKey) { return true; }
            @Override public Long getGrowthTimeSeconds(UUID uuid) { return null; }
            @Override public boolean setGrowthTimeSeconds(UUID uuid, long seconds) { writeGrowthTimeCalls.incrementAndGet(); return true; }
            @Override public PlayTime getPlayTime(UUID uuid, String server) { return null; }
            @Override public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) { return false; }
            @Override public boolean checkpointPlayTime(UUID uuid, String server, long deltaSeconds, long nowEpochSeconds) { return false; }
            @Override public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) { return false; }
            @Override public int mergePlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid, String server, long nowEpochSeconds) { return 0; }
            @Override public boolean upsertUsername(UUID uuid, String username) { return false; }
            @Override public String getUsername(UUID uuid) { return null; }
            @Override public UUID findUuidByUsername(String username) { return null; }
        };

        CoreConfig config = yamlConfig("""
                growth:
                  time-minutes: 60
                  time-min-minutes: 30
                  time-max-minutes: 120
                """);
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        FakePlayer player = new FakePlayer(UUID.randomUUID(), "Steve");

        GrowthEngine engine = new GrowthEngine(platform("srv-1"), new ProfileCache(), new UsernameCache(),
                NetworkMessenger.DISABLED, id -> player, config, failingReadStorage, genders);

        engine.loadPlayer(player, null);
        assertEquals(0, writeGrowthTimeCalls.get(), "Must never persist a random growth time when DB read failed");
    }

    @Test
    void tickSkipsCustomScalePlayersAndOfflineScaleClampsLowerBound() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
        assertTrue(storage.initialize());

        CoreConfig config = yamlConfig("scale:\n  min: 0.5\n  max: 1.0\n");
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        FakePlayer player = new FakePlayer(UUID.randomUUID(), "Fixed");

        GrowthEngine engine = new GrowthEngine(platform("srv-1"), new ProfileCache(), new UsernameCache(),
                NetworkMessenger.DISABLED, id -> player, config, storage, genders);

        engine.loadPlayer(player, null);
        AtomicBoolean ok = new AtomicBoolean();
        engine.setCustomScale(player, 0.8, v -> ok.set(true), () -> {});
        assertTrue(ok.get());

        engine.tick(List.of(player));
        assertEquals(0, player.blockChecks, "Custom-scale player should skip block collision scan on tick");
        assertEquals(0L, engine.secondsUntilFullGrowth(player));

        OfflineProfile lowOffline = new OfflineProfile(genders.getDefault(), 0.1, 3600L, 0L);
        assertEquals(0.5, engine.effectiveScale(lowOffline), 1e-6);
    }
}
