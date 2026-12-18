package org.misqzy.flectonegrowth.common.service;

import net.kyori.adventure.text.Component;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.config.CoreConfig;
import org.misqzy.flectonegrowth.common.config.YamlConfigView;
import org.misqzy.flectonegrowth.common.domain.Gender;
import org.misqzy.flectonegrowth.common.domain.GenderRegistry;
import org.misqzy.flectonegrowth.common.domain.ProfileCache;
import org.misqzy.flectonegrowth.common.domain.UsernameCache;
import org.misqzy.flectonegrowth.common.event.GrowthEventListener;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.network.SyncMessage;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.storage.YamlStorage;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class GrowthEngineEventTest {

    @TempDir Path tmp;

    private static final Scheduler IMMEDIATE = new Scheduler() {
        @Override public void runAsync(Runnable task) { task.run(); }
        @Override public void runSync(Runnable task) { task.run(); }
        @Override public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) { return () -> {}; }
    };

    @SuppressWarnings("unchecked")
    private static YamlConfigView yaml(String source) {
        Object loaded = new Yaml().load(source);
        return new YamlConfigView(loaded instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of());
    }

    private Platform platform() {
        return new Platform() {
            @Override public String name() { return "Test"; }
            @Override public String serverId() { return "srv-1"; }
            @Override public File dataFolder() { return tmp.toFile(); }
            @Override public Logger logger() { return Logger.getLogger("growth-event-test"); }
            @Override public Scheduler scheduler() { return IMMEDIATE; }
        };
    }

    private static final class StubPlayer implements PlatformPlayer {
        final UUID id;
        final String name;
        double scale = 0.5;
        long playedSeconds;

        StubPlayer(UUID id, String name, long playedSeconds) {
            this.id = id;
            this.name = name;
            this.playedSeconds = playedSeconds;
        }

        @Override public UUID uuid() { return id; }
        @Override public String name() { return name; }
        @Override public boolean isOnline() { return true; }
        @Override public boolean hasPermission(String p) { return true; }
        @Override public void sendMessage(Component c) {}
        @Override public long playedSeconds() { return playedSeconds; }
        @Override public Double currentScale() { return scale; }
        @Override public void applyScale(double scale) { this.scale = scale; }
        @Override public boolean isGrowthBlocked() { return false; }
    }

    @Test
    void scaleGenderAndMaxGrowthEventsFireOnTransitionsOnly() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("yaml"), tmp.toFile());
        assertTrue(storage.initialize());
        try {
            CoreConfig config = new CoreConfig(yaml("""
                    scale:
                      min: 0.5
                      max: 1.0
                    growth:
                      time-minutes: 10
                      time-min-minutes: 10
                      time-max-minutes: 10
                    network:
                      sync-enabled: false
                    """));
            GenderRegistry genders = new GenderRegistry(yaml("""
                    enabled: true
                    default: male
                    types:
                      male:
                        max-scale: 1.0
                      female:
                        max-scale: 0.9
                    """), config.maxScale());

            UUID uuid = UUID.randomUUID();
            StubPlayer player = new StubPlayer(uuid, "Alex", 0L);

            AtomicReference<Consumer<SyncMessage>> syncReceiver = new AtomicReference<>();
            NetworkMessenger messenger = new NetworkMessenger() {
                @Override public void broadcast(SyncMessage message) {}
                @Override public void onReceive(Consumer<SyncMessage> handler) { syncReceiver.set(handler); }
            };

            GrowthEngine engine = new GrowthEngine(platform(), new ProfileCache(), new UsernameCache(),
                    messenger, id -> uuid.equals(id) ? player : null, config, storage, genders);

            List<String> events = new ArrayList<>();
            engine.setEventListener(new GrowthEventListener() {
                @Override
                public void onScaleChanged(PlatformPlayer p, double prev, double next, ScaleChangeReason reason) {
                    events.add("scale:" + reason + ":" + String.format(java.util.Locale.ROOT, "%.2f->%.2f", prev, next));
                }

                @Override
                public void onGenderChanged(PlatformPlayer p, Gender prev, Gender next, GenderChangeReason reason) {
                    events.add("gender:" + reason + ":" + prev.key() + "->" + next.key());
                }

                @Override
                public void onMaxGrowthReached(PlatformPlayer p, Gender gender, double finalScale) {
                    events.add("max:" + gender.key() + ":" + String.format(java.util.Locale.ROOT, "%.2f", finalScale));
                }
            });

            // 1) Initial load at 0s -> already at min scale 0.5, no spurious events.
            engine.loadPlayer(player, null);
            assertTrue(events.isEmpty(), events.toString());

            // 2) Advance to 50% (300s / 600s) -> GROWTH_TICK scale change, not yet at max.
            player.playedSeconds = 300L;
            engine.tick(List.of(player));
            assertEquals(List.of("scale:GROWTH_TICK:0.50->0.75"), events);
            events.clear();

            // 3) Advance to 100% (600s) -> GROWTH_TICK scale change + exactly one MaxGrowthReached.
            player.playedSeconds = 600L;
            engine.tick(List.of(player));
            assertEquals(List.of("scale:GROWTH_TICK:0.75->1.00", "max:male:1.00"), events);
            events.clear();

            // 4) Subsequent tick at max does NOT re-fire MaxGrowthReached.
            player.playedSeconds = 900L;
            engine.tick(List.of(player));
            assertTrue(events.isEmpty(), events.toString());

            // 5) Change gender via command -> GenderChanged(COMMAND) + ScaleChanged(GENDER_CHANGE).
            engine.setGender(player, genders.resolve("female"), null, null);
            assertEquals(List.of("gender:COMMAND:male->female", "scale:GENDER_CHANGE:1.00->0.90"), events);
            events.clear();

            // 6) Custom scale set & remove fire CUSTOM_SET and CUSTOM_REMOVED.
            engine.setCustomScale(player, 0.70, null, null);
            assertEquals(List.of("scale:CUSTOM_SET:0.90->0.70"), events);
            events.clear();

            engine.removeCustomScale(player, null, null);
            assertEquals(List.of("scale:CUSTOM_REMOVED:0.70->0.90", "max:female:0.90"), events);
            events.clear();

            // 7) Remote sync gender change fires NETWORK_SYNC events.
            storage.setGenderKey(uuid, "male");
            syncReceiver.get().accept(SyncMessage.genderSet(uuid, "male", "srv-2"));
            assertEquals(List.of("gender:NETWORK_SYNC:female->male", "scale:NETWORK_SYNC:0.90->1.00"), events);
            events.clear();

            // 8) Re-logging as an already fully grown player does NOT re-fire MaxGrowthReached.
            engine.unloadPlayer(uuid);
            engine.loadPlayer(player, null);
            assertTrue(events.stream().noneMatch(e -> e.startsWith("max:")), events.toString());
        } finally {
            storage.close();
        }
    }

    @Test
    void throwingEventListenerDoesNotBreakScaleApplication() {
        YamlStorage storage = new YamlStorage(Logger.getLogger("yaml"), tmp.toFile());
        assertTrue(storage.initialize());
        try {
            CoreConfig config = new CoreConfig(yaml("""
                    scale:
                      min: 0.5
                      max: 1.0
                    growth:
                      time-minutes: 10
                    """));
            GenderRegistry genders = new GenderRegistry(yaml("{}"), config.maxScale());
            UUID uuid = UUID.randomUUID();
            StubPlayer player = new StubPlayer(uuid, "Steve", 300L);
            GrowthEngine engine = new GrowthEngine(platform(), new ProfileCache(), new UsernameCache(),
                    NetworkMessenger.DISABLED, id -> player, config, storage, genders);

            engine.setEventListener(new GrowthEventListener() {
                @Override
                public void onScaleChanged(PlatformPlayer p, double prev, double next, ScaleChangeReason reason) {
                    throw new IllegalStateException("third-party plugin bug");
                }
            });

            assertDoesNotThrow(() -> engine.loadPlayer(player, null));
            assertEquals(0.75, player.scale, 1e-6);
        } finally {
            storage.close();
        }
    }
}
