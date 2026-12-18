package org.misqzy.flectonegrowth.bukkit.command;

import lombok.RequiredArgsConstructor;
import org.bukkit.Bukkit;
import org.bukkit.Statistic;
import org.bukkit.World;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.incendo.cloud.annotations.Argument;
import org.incendo.cloud.annotations.Command;
import org.incendo.cloud.annotations.CommandDescription;
import org.incendo.cloud.annotations.Permission;
import org.misqzy.flectonegrowth.bukkit.BukkitPlayerAdapter;
import org.misqzy.flectonegrowth.bukkit.BukkitScheduler;
import org.misqzy.flectonegrowth.bukkit.FlectoneGrowthMessages;
import org.misqzy.flectonegrowth.bukkit.FlectoneGrowthPlugin;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.platform.Platform;
import org.misqzy.flectonegrowth.common.platform.PlatformPlayer;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;
import org.misqzy.flectonegrowth.common.storage.Storage;
import org.misqzy.flectonegrowth.common.storage.StorageFactory;
import org.misqzy.flectonegrowth.common.storage.StorageMigrator;
import org.misqzy.flectonegrowth.common.storage.StorageType;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * One-off admin tooling to seed this plugin's own playtime tracking from
 * Minecraft's built-in per-player {@link Statistic#PLAY_ONE_MINUTE}
 * statistic without blocking the main thread or touching NMS off-thread.
 */
@RequiredArgsConstructor
public final class MigrateCommand {

    private static final long TICKS_PER_SECOND = 20L;
    private static final Pattern PLAY_TIME_STAT = Pattern.compile("\"(?:minecraft:)?play_(?:time|one_minute)\"\\s*:\\s*(\\d+)");

    private final FlectoneGrowthPlugin plugin;
    private final FlectoneGrowthCore core;
    private final AtomicBoolean migrationInProgress = new AtomicBoolean(false);

    @Command("flectonegrowth|fg migrate playtime")
    @CommandDescription("Import every known player's vanilla playtime statistic into FlectoneGrowth's own tracking.")
    @Permission("flectonegrowth.admin.migrate")
    public void migratePlaytime(CommandSender sender) {
        if (!migrationInProgress.compareAndSet(false, true)) {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-playtime-already-running");
            return;
        }

        boolean handedOff = false;
        try {
            File statsDir = primaryStatsDir();
            if (!plugin.isEnabled()) return;

            if (BukkitScheduler.isFolia()) {
                // On Folia, each player's statistic must be read on that player's owning region thread.
                Map<UUID, Long> onlineSeconds = new ConcurrentHashMap<>();
                Map<UUID, String> onlineNames = new ConcurrentHashMap<>();
                List<CompletableFuture<Void>> futures = new ArrayList<>();
                for (Player player : Bukkit.getOnlinePlayers()) {
                    UUID uuid = player.getUniqueId();
                    CompletableFuture<Void> f = new CompletableFuture<>();
                    futures.add(f);
                    core.scheduler().runForPlayer(uuid, () -> {
                        try {
                            if (player.isOnline()) {
                                onlineSeconds.put(uuid, player.getStatistic(Statistic.PLAY_ONE_MINUTE) / TICKS_PER_SECOND);
                                onlineNames.put(uuid, player.getName());
                            }
                        } finally {
                            f.complete(null);
                        }
                    });
                }
                CompletableFuture.allOf(futures.toArray(CompletableFuture[]::new))
                        .whenComplete((ignored, err) -> runAsyncPlaytimeMigration(sender, statsDir, onlineSeconds, onlineNames));
            } else {
                // On classic Spigot/Paper, snapshot all online players directly on the main thread.
                Map<UUID, Long> onlineSeconds = new HashMap<>();
                Map<UUID, String> onlineNames = new HashMap<>();
                for (Player player : Bukkit.getOnlinePlayers()) {
                    long seconds = player.getStatistic(Statistic.PLAY_ONE_MINUTE) / TICKS_PER_SECOND;
                    onlineSeconds.put(player.getUniqueId(), seconds);
                    onlineNames.put(player.getUniqueId(), player.getName());
                }
                runAsyncPlaytimeMigration(sender, statsDir, onlineSeconds, onlineNames);
            }
            handedOff = true;
        } finally {
            if (!handedOff) {
                migrationInProgress.set(false);
            }
        }
    }

    private void runAsyncPlaytimeMigration(CommandSender sender, File statsDir,
                                           Map<UUID, Long> onlineSeconds, Map<UUID, String> onlineNames) {
        if (!plugin.isEnabled()) {
            migrationInProgress.set(false);
            return;
        }
        core.scheduler().runAsync(() -> {
                try {
                    Map<UUID, Long> secondsByUuid = new HashMap<>();
                    Map<UUID, String> namesByUuid = new HashMap<>(onlineNames);
                    int skipped = 0;

                    // Include online players from main-thread snapshot.
                    for (Map.Entry<UUID, Long> entry : onlineSeconds.entrySet()) {
                        if (entry.getValue() > 0L) secondsByUuid.put(entry.getKey(), entry.getValue());
                        else skipped++;
                    }

                    // Stream offline player stats JSON files off-thread (no main-thread listFiles() stall).
                    if (statsDir != null && statsDir.isDirectory()) {
                        try (DirectoryStream<Path> stream = Files.newDirectoryStream(statsDir.toPath(), "*.json")) {
                            for (Path path : stream) {
                                if (!Files.isRegularFile(path)) continue;
                                String fileName = path.getFileName().toString();
                                String uuidPart = fileName.substring(0, fileName.length() - ".json".length());
                                UUID uuid;
                                try {
                                    uuid = UUID.fromString(uuidPart);
                                } catch (IllegalArgumentException ignored) {
                                    skipped++;
                                    continue;
                                }
                                if (onlineSeconds.containsKey(uuid)) continue; // already captured live on main thread

                                long seconds = readPlaytimeSecondsFromFile(path.toFile());
                                if (seconds > 0L) secondsByUuid.put(uuid, seconds);
                                else skipped++;
                            }
                        } catch (IOException e) {
                            PluginLog.warn(plugin.getLogger(), "Scanning world stats directory", e);
                        }
                    }

                    int totalKnown = secondsByUuid.size() + skipped;
                    core.scheduler().runSync(() -> {
                        if (!(sender instanceof Player p) || p.isOnline()) {
                            FlectoneGrowthMessages.send(core, sender, "admin.migrate-playtime-started",
                                    Map.of("count", String.valueOf(totalKnown)));
                        }
                    });

                    GrowthEngine engine = core.growthEngine();
                    int migrated = engine.mergePlaytimeBatch(secondsByUuid, namesByUuid);
                    int finalSkipped = skipped + Math.max(0, secondsByUuid.size() - migrated);

                    core.scheduler().runSync(() -> {
                        if (!(sender instanceof Player p) || p.isOnline()) {
                            FlectoneGrowthMessages.send(core, sender, "admin.migrate-playtime-done", Map.of(
                                    "migrated", String.valueOf(migrated),
                                    "skipped", String.valueOf(finalSkipped)));

                            if (!core.config().networkSyncEnabled()) {
                                FlectoneGrowthMessages.send(core, sender, "admin.migrate-playtime-sync-disabled");
                                return;
                            }
                        }

                        if (core.config().networkSyncEnabled()) {
                            List<PlatformPlayer> online = Bukkit.getOnlinePlayers().stream()
                                    .<PlatformPlayer>map(BukkitPlayerAdapter::new)
                                    .toList();
                            engine.refreshAfterReload(online);
                        }
                    });
                } catch (RuntimeException e) {
                    PluginLog.error(plugin.getLogger(), "Playtime migration", e);
                    core.scheduler().runSync(() -> {
                        if (!(sender instanceof Player p) || p.isOnline()) {
                            FlectoneGrowthMessages.send(core, sender, "command.error");
                        }
                    });
                } finally {
                    migrationInProgress.set(false);
                }
            });
    }

    @Command("flectonegrowth|fg migrate storage <from> <to>")
    @CommandDescription("Migrate all player data from one storage backend to another (YAML, H2, MYSQL, MARIADB).")
    @Permission("flectonegrowth.admin.migrate")
    public void migrateStorage(CommandSender sender,
                               @Argument(value = "from", suggestions = "storage-types") String rawFrom,
                               @Argument(value = "to", suggestions = "storage-types") String rawTo) {
        StorageType from = parseStorageType(rawFrom);
        if (from == null) {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-invalid-type", Map.of("type", rawFrom));
            return;
        }
        StorageType to = parseStorageType(rawTo);
        if (to == null) {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-invalid-type", Map.of("type", rawTo));
            return;
        }
        if (from == to) {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-same", Map.of("type", from.name()));
            return;
        }
        if (!migrationInProgress.compareAndSet(false, true)) {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-playtime-already-running");
            return;
        }

        boolean handedOff = false;
        try {
            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-started",
                    Map.of("from", from.name(), "to", to.name()));

            if (!plugin.isEnabled()) return;

            core.scheduler().runAsync(() -> {
                Storage tempSource = null;
                Storage tempTarget = null;
                try {
                    Storage active = core.storage();
                    Platform platform = core.platform();

                    if (from == active.type()) {
                        // Persist active online sessions before exporting from the live storage.
                        core.growthEngine().checkpointActiveSessions();
                    }

                    Storage source;
                    if (from == active.type()) {
                        source = active;
                    } else {
                        tempSource = StorageFactory.createForType(
                                from, platform.logger(), platform.dataFolder(), core.config(), platform.driverProvider());
                        if (!tempSource.initialize()) {
                            throw new IllegalStateException("Could not initialize source storage " + from);
                        }
                        source = tempSource;
                    }

                    Storage target;
                    if (to == active.type()) {
                        target = active;
                    } else {
                        tempTarget = StorageFactory.createForType(
                                to, platform.logger(), platform.dataFolder(), core.config(), platform.driverProvider());
                        if (!tempTarget.initialize()) {
                            throw new IllegalStateException("Could not initialize target storage " + to);
                        }
                        target = tempTarget;
                    }

                    StorageMigrator.Result result = StorageMigrator.migrate(source, target);

                    boolean wroteToActive = (to == active.type());
                    core.scheduler().runSync(() -> {
                        if (!(sender instanceof Player p) || p.isOnline()) {
                            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-done", Map.of(
                                    "from", from.name(),
                                    "to", to.name(),
                                    "players", String.valueOf(result.playersMigrated()),
                                    "playtimes", String.valueOf(result.playtimeBucketsMigrated())));
                        }
                        if (wroteToActive) {
                            List<PlatformPlayer> online = Bukkit.getOnlinePlayers().stream()
                                    .<PlatformPlayer>map(BukkitPlayerAdapter::new)
                                    .toList();
                            core.growthEngine().refreshAfterReload(online);
                        }
                    });
                } catch (RuntimeException | LinkageError e) {
                    PluginLog.error(plugin.getLogger(), "Storage migration " + from + " -> " + to, e);
                    core.scheduler().runSync(() -> {
                        if (!(sender instanceof Player p) || p.isOnline()) {
                            FlectoneGrowthMessages.send(core, sender, "admin.migrate-storage-failed",
                                    Map.of("from", from.name(), "to", to.name()));
                        }
                    });
                } finally {
                    if (tempTarget != null) {
                        try { tempTarget.close(); } catch (RuntimeException ignored) {}
                    }
                    if (tempSource != null) {
                        try { tempSource.close(); } catch (RuntimeException ignored) {}
                    }
                    migrationInProgress.set(false);
                }
            });
            handedOff = true;
        } finally {
            if (!handedOff) {
                migrationInProgress.set(false);
            }
        }
    }

    private static StorageType parseStorageType(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return StorageType.valueOf(raw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    /** Primary world's {@code stats/} directory, or {@code null} if unavailable. */
    public static File primaryStatsDir() {
        List<World> worlds = Bukkit.getWorlds();
        if (worlds.isEmpty()) return null;
        return new File(worlds.get(0).getWorldFolder(), "stats");
    }

    /** Reads an offline player's vanilla {@code play_time} stat directly from {@code world/stats/<uuid>.json}. */
    public static long readOfflinePlaytimeSeconds(File statsDir, UUID uuid) {
        if (statsDir == null || uuid == null) return 0L;
        File file = new File(statsDir, uuid + ".json");
        return file.isFile() ? readPlaytimeSecondsFromFile(file) : 0L;
    }

    private static long readPlaytimeSecondsFromFile(File file) {
        try {
            String json = Files.readString(file.toPath(), StandardCharsets.UTF_8);
            Matcher matcher = PLAY_TIME_STAT.matcher(json);
            if (matcher.find()) {
                return Long.parseLong(matcher.group(1)) / TICKS_PER_SECOND;
            }
        } catch (IOException | NumberFormatException ignored) {
            // Unreadable/corrupt stat file - treat as 0
        }
        return 0L;
    }
}
