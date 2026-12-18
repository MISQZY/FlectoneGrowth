package org.misqzy.flectonegrowth.bukkit.api;

import net.kyori.adventure.text.Component;
import org.bukkit.entity.Player;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.config.ConfigBundle;
import org.misqzy.flectonegrowth.common.config.ConfigView;
import org.misqzy.flectonegrowth.common.config.YamlConfigView;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.network.NetworkMessenger;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.platform.ScheduledTask;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.service.ScaleMath;
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class FlectoneGrowthAPIImplTest {

    @TempDir
    Path tempDir;

    @SuppressWarnings("unchecked")
    private static ConfigView yaml(String source) {
        Object loaded = new Yaml().load(source);
        return new YamlConfigView(loaded instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of());
    }

    /**
     * Strict Bukkit {@link Player} proxy that ONLY permits {@link Player#getUniqueId()}.
     * Any attempt to call main-thread Bukkit/NMS methods ({@code getAttribute}, {@code getStatistic},
     * {@code isOnline}, etc.) fails the test immediately — proving the API is safe off-thread.
     */
    private static Player uuidOnlyBukkitPlayer(UUID uuid) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    if ("getUniqueId".equals(method.getName()) && method.getParameterCount() == 0) {
                        return uuid;
                    }
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("hashCode".equals(method.getName())) return uuid.hashCode();
                    if ("toString".equals(method.getName())) return "UuidOnlyPlayer[" + uuid + "]";
                    throw new AssertionError("API must not touch Bukkit method: " + method.getName());
                }
        );
    }

    private static Platform inlinePlatform(File dataFolder) {
        Scheduler inline = new Scheduler() {
            @Override public void runSync(Runnable task) { task.run(); }
            @Override public void runAsync(Runnable task) { task.run(); }
            @Override public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) { return () -> {}; }
        };
        return new Platform() {
            @Override public String name() { return "TestBukkit"; }
            @Override public String serverId() { return "srv-test"; }
            @Override public File dataFolder() { return dataFolder; }
            @Override public Logger logger() { return Logger.getLogger("FlectoneGrowthAPITest"); }
            @Override public Scheduler scheduler() { return inline; }
        };
    }

    private static final class StubPlatformPlayer implements PlatformPlayer {
        private final UUID uuid;
        private final String name;
        private double scale = 0.5;
        private final long localPlaytimeSeconds;

        StubPlatformPlayer(UUID uuid, String name, long localPlaytimeSeconds) {
            this.uuid = uuid;
            this.name = name;
            this.localPlaytimeSeconds = localPlaytimeSeconds;
        }

        @Override public UUID uuid() { return uuid; }
        @Override public String name() { return name; }
        @Override public boolean isOnline() { return true; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public void sendMessage(Component component) {}
        @Override public Double currentScale() { return scale; }
        @Override public void applyScale(double scale) { this.scale = scale; }
        @Override public long playedSeconds() { return localPlaytimeSeconds; }
        @Override public boolean isGrowthBlocked() { return false; }
    }

    @Test
    void apiReadsThreadSafeSnapshotsAndSupportsLocaleOverride() {
        ConfigBundle bundle = new ConfigBundle(
                yaml("""
                        locale: en
                        storage:
                          type: YAML
                        scale:
                          min: 0.5
                          max: 1.0
                        growth:
                          time-minutes: 60
                          time-min-minutes: 60
                          time-max-minutes: 60
                        network:
                          sync-enabled: false
                        """),
                yaml("""
                        enabled: true
                        default: male
                        types:
                          male:
                            max-scale: 1.0
                          female:
                            max-scale: 0.9
                        """),
                Map.of(
                        "en", yaml("""
                                gender:
                                  display:
                                    male: Male
                                    female: Female
                                """),
                        "ru", yaml("""
                                gender:
                                  display:
                                    male: Мужской
                                    female: Женский
                                """)
                ),
                yaml("{}"),
                Map::of
        );

        UUID uuid = UUID.randomUUID();
        StubPlatformPlayer stub = new StubPlatformPlayer(uuid, "Alex", 1800L);
        FlectoneGrowthCore core = FlectoneGrowthCore.bootstrap(
                inlinePlatform(tempDir.toFile()),
                NetworkMessenger.DISABLED,
                id -> uuid.equals(id) ? stub : null,
                bundle
        );
        try {
            FlectoneGrowthAPI api = new FlectoneGrowthAPIImpl(core);
            Player bukkitPlayer = uuidOnlyBukkitPlayer(uuid);

            // Null and not-yet-loaded players return empty without calling Bukkit methods.
            assertEquals(Optional.empty(), api.getHeight(null));
            assertEquals(OptionalLong.empty(), api.getGrowthRemainingSeconds(null));
            assertEquals(Optional.empty(), api.getHeight(bukkitPlayer));
            assertEquals(Optional.empty(), api.getGenderDisplayName(bukkitPlayer, "ru_RU"));
            assertEquals(ScaleMath.toMeters(0.5), api.getMinHeight(), 1e-9);

            // Load player and set gender to female (max scale 0.9, 1800/3600s = 50% -> scale 0.7).
            core.growthEngine().loadPlayer(stub, null);
            core.growthEngine().setGender(stub, core.genderRegistry().resolve("female"), null, null);

            assertEquals(Optional.of("female"), api.getGender(bukkitPlayer));
            assertEquals(Optional.of("Female"), api.getGenderDisplayName(bukkitPlayer));
            assertEquals(Optional.of("Женский"), api.getGenderDisplayName(bukkitPlayer, "ru_RU"));
            assertEquals(Optional.of("Женский"), api.getGenderDisplayName(bukkitPlayer, "ru"));
            assertEquals(Optional.of("Female"), api.getGenderDisplayName(bukkitPlayer, "fr_FR"));
            assertEquals(Optional.of("Female"), api.getGenderDisplayName(bukkitPlayer, null));

            assertEquals(ScaleMath.toMeters(0.9), api.getMaxHeight(bukkitPlayer).orElseThrow(), 1e-9);
            assertEquals(0.7, api.getScale(bukkitPlayer).orElseThrow(), 1e-6);
            assertEquals(ScaleMath.toMeters(0.7), api.getHeight(bukkitPlayer).orElseThrow(), 1e-6);
            assertEquals(0.5, api.getGrowthProgress(bukkitPlayer).orElseThrow(), 1e-3);
            assertTrue(api.getGrowthRemainingSeconds(bukkitPlayer).orElseThrow() <= 1800L);
            assertEquals(Optional.of(false), api.isAtMaxGrowth(bukkitPlayer));
            assertEquals(Optional.of(false), api.hasCustomScale(bukkitPlayer));

            // Custom scale overrides growth progress and remaining time.
            core.growthEngine().setCustomScale(stub, 0.85, null, null);
            assertEquals(Optional.of(true), api.hasCustomScale(bukkitPlayer));
            assertEquals(0.85, api.getScale(bukkitPlayer).orElseThrow(), 1e-6);
            assertEquals(1.0, api.getGrowthProgress(bukkitPlayer).orElseThrow(), 1e-9);
            assertEquals(OptionalLong.of(0L), api.getGrowthRemainingSeconds(bukkitPlayer));
            assertEquals(Optional.of(false), api.isAtMaxGrowth(bukkitPlayer));

            // After unload, API returns empty again.
            core.growthEngine().unloadPlayer(uuid);
            assertEquals(Optional.empty(), api.getScale(bukkitPlayer));
            assertEquals(OptionalLong.empty(), api.getGrowthRemainingSeconds(bukkitPlayer));
        } finally {
            core.shutdown();
        }
    }
}
