package org.misqzy.flectonegrowth.bukkit.integration;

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
import org.yaml.snakeyaml.Yaml;

import java.io.File;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PlaceholderAPIHookTest {

    @TempDir
    Path tempDir;

    @SuppressWarnings("unchecked")
    private static ConfigView yaml(String source) {
        Object loaded = new Yaml().load(source);
        return new YamlConfigView(loaded instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of());
    }

    /** Strict Bukkit Player proxy allowing only {@code getUniqueId()} (proves async/thread safety). */
    private static Player uuidOnlyPlayer(UUID uuid) {
        return (Player) Proxy.newProxyInstance(
                Player.class.getClassLoader(),
                new Class<?>[]{Player.class},
                (proxy, method, args) -> {
                    if ("getUniqueId".equals(method.getName()) && method.getParameterCount() == 0) return uuid;
                    if ("equals".equals(method.getName())) return proxy == args[0];
                    if ("hashCode".equals(method.getName())) return uuid.hashCode();
                    throw new AssertionError("PlaceholderAPIHook must not touch Bukkit method: " + method.getName());
                }
        );
    }

    private static final Scheduler INLINE = new Scheduler() {
        @Override public void runSync(Runnable task) { task.run(); }
        @Override public void runAsync(Runnable task) { task.run(); }
        @Override public ScheduledTask runSyncTimer(Runnable task, long delayMillis, long periodMillis) { return () -> {}; }
    };

    private Platform platform() {
        return new Platform() {
            @Override public String name() { return "TestBukkit"; }
            @Override public String serverId() { return "srv-test"; }
            @Override public File dataFolder() { return tempDir.toFile(); }
            @Override public Logger logger() { return Logger.getLogger("PapiHookTest"); }
            @Override public Scheduler scheduler() { return INLINE; }
        };
    }

    private static final class StubPlatformPlayer implements PlatformPlayer {
        private final UUID uuid;
        private final String name;
        private final String locale;
        private double scale = 0.5;
        private final long playedSeconds;

        StubPlatformPlayer(UUID uuid, String name, String locale, long playedSeconds) {
            this.uuid = uuid;
            this.name = name;
            this.locale = locale;
            this.playedSeconds = playedSeconds;
        }

        @Override public UUID uuid() { return uuid; }
        @Override public String name() { return name; }
        @Override public boolean isOnline() { return true; }
        @Override public boolean hasPermission(String permission) { return true; }
        @Override public String locale() { return locale; }
        @Override public void sendMessage(Component component) {}
        @Override public Double currentScale() { return scale; }
        @Override public void applyScale(double scale) { this.scale = scale; }
        @Override public long playedSeconds() { return playedSeconds; }
        @Override public boolean isGrowthBlocked() { return false; }
    }

    private ConfigBundle bundle() {
        return new ConfigBundle(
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
                                height:
                                  unit: 'm'
                                gender:
                                  display:
                                    male: 'Male'
                                    female: 'Female'
                                time:
                                  days: 'd'
                                  hours: 'h'
                                  mins: 'm'
                                  seconds: 's'
                                """),
                        "ru", yaml("""
                                height:
                                  unit: 'м'
                                gender:
                                  display:
                                    male: 'Мужской'
                                    female: 'Женский'
                                time:
                                  days: 'д'
                                  hours: 'ч'
                                  mins: 'м'
                                  seconds: 'с'
                                """)
                ),
                yaml("{}"),
                Map::of
        );
    }

    @Test
    void relationalPlaceholdersLocalizeSubjectDataInViewersClientLanguage() {
        UUID enOwnerId = UUID.randomUUID();
        UUID ruViewerId = UUID.randomUUID();
        StubPlatformPlayer enOwnerStub = new StubPlatformPlayer(enOwnerId, "EnglishOwner", "en_US", 1800L);
        StubPlatformPlayer ruViewerStub = new StubPlatformPlayer(ruViewerId, "RussianViewer", "ru_RU", 600L);

        FlectoneGrowthCore core = FlectoneGrowthCore.bootstrap(
                platform(),
                NetworkMessenger.DISABLED,
                id -> id.equals(enOwnerId) ? enOwnerStub : (id.equals(ruViewerId) ? ruViewerStub : null),
                bundle()
        );
        try {
            core.growthEngine().loadPlayer(enOwnerStub, null);
            core.growthEngine().loadPlayer(ruViewerStub, null);
            core.growthEngine().setGender(enOwnerStub, core.genderRegistry().resolve("male"), null, null);
            core.growthEngine().setGender(ruViewerStub, core.genderRegistry().resolve("female"), null, null);

            PlaceholderAPIHook hook = new PlaceholderAPIHook(core, INLINE, null);
            Player enOwner = uuidOnlyPlayer(enOwnerId);
            Player ruViewer = uuidOnlyPlayer(ruViewerId);

            // Standard onRequest only sees the owner's locale (English).
            assertEquals("Male", hook.onRequest(enOwner, "gender"));
            assertTrue(hook.onRequest(enOwner, "height_full").endsWith(" m"));

            // Relational %rel_flectonegrowth_*% (FlectonePulse / standard PAPI order: one=owner, two=viewer):
            // Russian viewer looking at English male owner sees Russian labels for the owner's stats!
            assertEquals("Мужской", hook.onPlaceholderRequest(enOwner, ruViewer, "gender"));
            assertTrue(hook.onPlaceholderRequest(enOwner, ruViewer, "height_full").endsWith(" м"));
            assertTrue(hook.onPlaceholderRequest(enOwner, ruViewer, "growth_remaining_formatted").contains("м"));

            // Conversely, English viewer looking at Russian female owner sees English labels!
            assertEquals("Female", hook.onPlaceholderRequest(ruViewer, enOwner, "gender"));
            assertTrue(hook.onPlaceholderRequest(ruViewer, enOwner, "height_full").endsWith(" m"));

            // Inverted %rel_flectonegrowth_target_*% (NEZNAMY/TAB order: one=viewer, two=target):
            // Russian viewer (one) looking at English male target (two) sees Russian labels!
            assertEquals("Мужской", hook.onPlaceholderRequest(ruViewer, enOwner, "target_gender"));
            assertTrue(hook.onPlaceholderRequest(ruViewer, enOwner, "target_height_full").endsWith(" м"));
            assertEquals("Female", hook.onPlaceholderRequest(enOwner, ruViewer, "target_gender"));

            // Unknown key returns null; null viewer falls back to subject's locale.
            assertNull(hook.onPlaceholderRequest(enOwner, ruViewer, "nonexistent"));
            assertEquals("Male", hook.onPlaceholderRequest(enOwner, null, "gender"));

            // Raw gender key (language-independent)
            assertEquals("male", hook.onRequest(enOwner, "gender_key"));
            assertEquals("female", hook.onRequest(ruViewer, "gender_key"));
            assertEquals("male", hook.onPlaceholderRequest(enOwner, ruViewer, "gender_key"));

            // Explicit locale suffixes override owner's client language (ideal for per-locale FlectonePulse configs)
            assertEquals("Мужской", hook.onRequest(enOwner, "gender_ru"));
            assertEquals("Мужской", hook.onRequest(enOwner, "gender_ru_ru"));
            assertEquals("Female", hook.onRequest(ruViewer, "gender_en"));
            assertEquals("Female", hook.onRequest(ruViewer, "gender_server")); // server default is "en"
            assertTrue(hook.onRequest(enOwner, "height_full_ru").endsWith(" м"));
            assertTrue(hook.onRequest(ruViewer, "height_full_en").endsWith(" m"));
            assertTrue(hook.onRequest(enOwner, "growth_remaining_formatted_ru").contains("м"));
            assertTrue(hook.onRequest(ruViewer, "growth_remaining_formatted_en").contains("m"));

            // Unknown locale suffix returns null rather than silently matching
            assertNull(hook.onRequest(enOwner, "gender_zz"));
            assertNull(hook.onRequest(enOwner, "height_full_"));
        } finally {
            core.shutdown();
        }
    }
}
