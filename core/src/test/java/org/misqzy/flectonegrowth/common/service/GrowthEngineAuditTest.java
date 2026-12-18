package org.misqzy.flectonegrowth.common.service;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.config.ConfigBundle;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.config.MapConfigView;
import org.misqzy.flectonegrowth.common.config.YamlConfigView;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.PlayerProfile;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.storage.JdbcDriverProvider;
import org.misqzy.flectonegrowth.common.storage.Storage;
import org.misqzy.flectonegrowth.common.storage.StorageType;
import org.misqzy.flectonegrowth.common.storage.YamlStorage;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GrowthEngineAuditTest {

    @TempDir Path tmp;

    private static CoreConfig yamlConfig(String yaml) {
        return new CoreConfig(new YamlConfigView(new Yaml().load(yaml)));
    }

    private static final class StubPlayer implements PlatformPlayer {
        final UUID id;
        final String name;
        volatile boolean online = true;
        volatile double scale = 0.3;

        StubPlayer(UUID id, String name) {
            this.id = id;
            this.name = name;
        }

        @Override public UUID uuid() { return id; }
        @Override public String name() { return name; }
        @Override public boolean isOnline() { return online; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public void sendMessage(Component component) {}
        @Override public long playedSeconds() { return 0L; }
        @Override public Double currentScale() { return scale; }
        @Override public void applyScale(double scale) { this.scale = scale; }
        @Override public boolean isGrowthBlocked() { return false; }
    }

    @Test
    void negativeNanoTimeSessionsCountElapsedSecondsCorrectly() {
        PlayerProfile profile = new PlayerProfile(UUID.randomUUID(), new Gender("male", 1.0));
        assertFalse(profile.hasActiveSession());
        assertEquals(0L, profile.sessionElapsedSeconds(-1_000_000_000L));

        profile.startSession(-5_000_000_000L);
        assertTrue(profile.hasActiveSession());
        assertEquals(-5_000_000_000L, profile.sessionStartNanos());
        assertEquals(3L, profile.sessionElapsedSeconds(-2_000_000_000L));
        // Wrap-around across zero from negative to positive
        assertEquals(7L, profile.sessionElapsedSeconds(2_000_000_000L));

        profile.clearSession();
        assertFalse(profile.hasActiveSession());
        assertEquals(0L, profile.sessionElapsedSeconds(10_000_000_000L));
    }

    @Test
    void runSerializedHandlesThrowingSchedulerWithoutChmRecursiveUpdate() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
        assertTrue(storage.initialize());

        Scheduler throwingScheduler = new Scheduler() {
            @Override public void runAsync(Runnable task) { throw new IllegalStateException("executor rejected"); }
            @Override public void runSync(Runnable task) { task.run(); }
            @Override public ScheduledTask runSyncTimer(Runnable task, long d, long p) { return () -> {}; }
        };
        Platform platform = new Platform() {
            @Override public String name() { return "Test"; }
            @Override public String serverId() { return "srv-1"; }
            @Override public File dataFolder() { return tmp.toFile(); }
            @Override public Logger logger() { return Logger.getLogger("test"); }
            @Override public Scheduler scheduler() { return throwingScheduler; }
        };

        CoreConfig config = yamlConfig("scale:\n  min: 0.3\n  max: 1.0\n");
        GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
        GrowthEngine engine = new GrowthEngine(platform, new ProfileCache(), new UsernameCache(),
                NetworkMessenger.DISABLED, id -> null, config, storage, genders);

        StubPlayer player = new StubPlayer(UUID.randomUUID(), "Steve");
        // Must NOT throw ConcurrentHashMap IllegalStateException("Recursive update")
        assertDoesNotThrow(() -> engine.loadPlayer(player, null));
        assertDoesNotThrow(() -> engine.loadPlayer(player, null));
    }

    @Test
    void drainPendingAwaitsUnloadCheckpointAndSyncCoalescesBursts() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Scheduler asyncScheduler = new Scheduler() {
                @Override public void runAsync(Runnable task) { pool.execute(task); }
                @Override public void runSync(Runnable task) { task.run(); }
                @Override public ScheduledTask runSyncTimer(Runnable task, long d, long p) { return () -> {}; }
            };
            Platform platform = new Platform() {
                @Override public String name() { return "Test"; }
                @Override public String serverId() { return "srv-1"; }
                @Override public File dataFolder() { return tmp.toFile(); }
                @Override public Logger logger() { return Logger.getLogger("test"); }
                @Override public Scheduler scheduler() { return asyncScheduler; }
            };

            YamlStorage backing = new YamlStorage(Logger.getLogger("test"), tmp.toFile());
            assertTrue(backing.initialize());

            AtomicInteger loadCalls = new AtomicInteger();
            CountDownLatch slowSyncGate = new CountDownLatch(1);
            Storage spyStorage = new Storage() {
                @Override public boolean initialize() { return backing.initialize(); }
                @Override public void close() { backing.close(); }
                @Override public boolean testConnection() { return backing.testConnection(); }
                @Override public StorageType type() { return backing.type(); }
                @Override public StoredPlayerData loadStoredData(UUID uuid, String server) {
                    int call = loadCalls.incrementAndGet();
                    if (call == 2) {
                        try { slowSyncGate.await(2, TimeUnit.SECONDS); } catch (InterruptedException ignored) {}
                    }
                    return backing.loadStoredData(uuid, server);
                }
                @Override public Double getCustomScale(UUID uuid) { return backing.getCustomScale(uuid); }
                @Override public boolean setCustomScale(UUID uuid, double scale) { return backing.setCustomScale(uuid, scale); }
                @Override public boolean removeCustomScale(UUID uuid) { return backing.removeCustomScale(uuid); }
                @Override public String getGenderKey(UUID uuid) { return backing.getGenderKey(uuid); }
                @Override public boolean setGenderKey(UUID uuid, String genderKey) { return backing.setGenderKey(uuid, genderKey); }
                @Override public Long getGrowthTimeSeconds(UUID uuid) { return backing.getGrowthTimeSeconds(uuid); }
                @Override public boolean setGrowthTimeSeconds(UUID uuid, long seconds) { return backing.setGrowthTimeSeconds(uuid, seconds); }
                @Override public PlayTime getPlayTime(UUID uuid, String server) { return backing.getPlayTime(uuid, server); }
                @Override public boolean recordJoin(UUID uuid, String server, long now) { return backing.recordJoin(uuid, server, now); }
                @Override public boolean checkpointPlayTime(UUID uuid, String server, long d, long now) { return backing.checkpointPlayTime(uuid, server, d, now); }
                @Override public boolean addPlayTime(UUID uuid, String server, long s, long now) { return backing.addPlayTime(uuid, server, s, now); }
                @Override public int mergePlayTimeBatch(Map<UUID, Long> s, Map<UUID, String> n, String srv, long now) { return backing.mergePlayTimeBatch(s, n, srv, now); }
                @Override public boolean upsertUsername(UUID uuid, String u) { return backing.upsertUsername(uuid, u); }
                @Override public String getUsername(UUID uuid) { return backing.getUsername(uuid); }
                @Override public UUID findUuidByUsername(String u) { return backing.findUuidByUsername(u); }
            };

            AtomicReference<Consumer<SyncMessage>> syncReceiver = new AtomicReference<>();
            NetworkMessenger messenger = new NetworkMessenger() {
                @Override public void broadcast(SyncMessage message) {}
                @Override public void onReceive(Consumer<SyncMessage> handler) { syncReceiver.set(handler); }
            };

            CoreConfig config = yamlConfig("""
                    network:
                      sync-enabled: true
                      include-server: true
                      per-server: false
                    scale:
                      min: 0.3
                      max: 1.0
                    """);
            GenderRegistry genders = new GenderRegistry(new MapConfigView(Map.of()), 1.0);
            UUID uuid = UUID.randomUUID();
            StubPlayer player = new StubPlayer(uuid, "Alex");

            GrowthEngine engine = new GrowthEngine(platform, new ProfileCache(), new UsernameCache(),
                    messenger, id -> id.equals(uuid) ? player : null, config, spyStorage, genders);

            CountDownLatch loadedLatch = new CountDownLatch(1);
            engine.loadPlayer(player, loadedLatch::countDown);
            assertTrue(loadedLatch.await(3, TimeUnit.SECONDS));

            // Flood 20 sync frames while the first refresh is paused -> coalesced to at most 2 DB reads.
            backing.setCustomScale(uuid, 0.77);
            for (int i = 0; i < 20; i++) {
                syncReceiver.get().accept(SyncMessage.scaleSet(uuid, 0.77, "srv-2"));
            }
            backing.setCustomScale(uuid, 0.88);
            syncReceiver.get().accept(SyncMessage.scaleSet(uuid, 0.88, "srv-2"));
            slowSyncGate.countDown();

            engine.drainPending(Duration.ofSeconds(3));
            assertEquals(0.88, player.scale, 1e-6, "Trailing sync update must not be dropped");
            assertTrue(loadCalls.get() <= 4, "20 flooded sync frames should coalesce, got " + loadCalls.get() + " DB reads");

            // Unload queues async checkpoint -> drainPending guarantees completion before storage.close()
            engine.unloadPlayer(uuid);
            engine.drainPending(Duration.ofSeconds(3));
            assertNotNull(backing.getPlayTime(uuid, ""));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void coreReloadPinsNetworkSyncEnabledAndFallsBackToYamlWhenSqlDriverFails() {
        Scheduler immediate = new Scheduler() {
            @Override public void runAsync(Runnable task) { task.run(); }
            @Override public void runSync(Runnable task) { task.run(); }
            @Override public ScheduledTask runSyncTimer(Runnable task, long d, long p) { return () -> {}; }
        };
        JdbcDriverProvider failingDriver = type -> {
            throw new LinkageError("corrupted driver jar");
        };
        Platform platform = new Platform() {
            @Override public String name() { return "Test"; }
            @Override public String serverId() { return "srv-1"; }
            @Override public File dataFolder() { return tmp.toFile(); }
            @Override public Logger logger() { return Logger.getLogger("test"); }
            @Override public Scheduler scheduler() { return immediate; }
            @Override public JdbcDriverProvider driverProvider() { return failingDriver; }
        };

        // H2 driver throws LinkageError -> core must gracefully fall back to YAML instead of crashing.
        YamlConfigView mainCfg = new YamlConfigView(Map.of(
                "storage", Map.of("type", "H2"),
                "network", Map.of("sync-enabled", false)
        ));
        ConfigBundle initial = new ConfigBundle(mainCfg, new MapConfigView(Map.of()),
                Map.of("en", new MapConfigView(Map.of())), new MapConfigView(Map.of()), Map::of);

        FlectoneGrowthCore core = FlectoneGrowthCore.bootstrap(platform, NetworkMessenger.DISABLED, id -> null, initial);
        try {
            assertEquals(StorageType.YAML, core.storage().type());
            assertFalse(core.config().networkSyncEnabled());

            // Flipping network.sync-enabled on reload must remain pinned to boot-time false.
            YamlConfigView reloadedMain = new YamlConfigView(Map.of(
                    "storage", Map.of("type", "YAML"),
                    "network", Map.of("sync-enabled", true)
            ));
            core.reload(new ConfigBundle(reloadedMain, new MapConfigView(Map.of()),
                    Map.of("en", new MapConfigView(Map.of())), new MapConfigView(Map.of()), Map::of));
            assertFalse(core.config().networkSyncEnabled(), "network.sync-enabled must stay pinned until restart");
        } finally {
            core.shutdown();
        }
    }
}
