package org.misqzy.flectonegrowth.common.storage;

import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.representer.Representer;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Logger;

/**
 * Flat-file storage using plain SnakeYAML (no Bukkit {@code FileConfiguration}
 * dependency), so it can run unmodified on any platform module.
 */
public final class YamlStorage implements Storage {

    /** 50 MB code-point limit so large servers don't crash on SnakeYAML's 3 MB default. */
    private static final int MAX_YAML_CODE_POINTS = 50 * 1024 * 1024;

    private final Logger logger;
    private final File file;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Yaml yaml;

    private Map<String, Object> root = new HashMap<>();
    /** O(1) lowercase username -> UUID index, always mutated/read under {@link #lock}. */
    private final Map<String, UUID> usernameIndex = new HashMap<>();

    public YamlStorage(Logger logger, File dataFolder) {
        this.logger = logger;
        this.file = new File(new File(dataFolder, "data"), "player_data.yml");

        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setCodePointLimit(MAX_YAML_CODE_POINTS);
        loaderOptions.setMaxAliasesForCollections(100);

        DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        this.yaml = new Yaml(new SafeConstructor(loaderOptions), new Representer(dumperOptions), dumperOptions, loaderOptions);
    }

    @Override
    @SuppressWarnings("unchecked")
    public boolean initialize() {
        lock.writeLock().lock();
        try {
            File parent = file.getParentFile();
            if (parent != null) //noinspection ResultOfMethodCallIgnored
                parent.mkdirs();

            if (!file.exists()) {
                if (!file.createNewFile() && !file.exists()) {
                    logger.severe("YAML initialisation failed: could not create " + file.getAbsolutePath());
                    return false;
                }
            } else if (file.length() > 0) {
                try (InputStreamReader reader = new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8)) {
                    Object loaded = yaml.load(reader);
                    if (loaded instanceof Map<?, ?> m) {
                        root = new HashMap<>((Map<String, Object>) m);
                    } else if (loaded != null) {
                        logger.severe("YAML initialisation failed: " + file.getAbsolutePath()
                                + " does not contain a top-level mapping (refusing to overwrite).");
                        return false;
                    }
                }
            }
            sectionForWrite("scales");
            sectionForWrite("genders");
            sectionForWrite("growth-times");
            sectionForWrite("playtimes");
            sectionForWrite("players");
            rebuildUsernameIndex();
            return true;
        } catch (IOException | YAMLException e) {
            PluginLog.error(logger, "YAML initialisation", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    private void rebuildUsernameIndex() {
        usernameIndex.clear();
        Map<String, Object> players = sectionOrNull("players");
        if (players == null) return;
        for (Map.Entry<String, Object> e : players.entrySet()) {
            if (!(e.getValue() instanceof Map<?, ?> entry)) continue;
            Object v = entry.get("username");
            if (v == null) continue;
            String name = String.valueOf(v);
            if (name.isBlank()) continue;
            try {
                usernameIndex.put(name.toLowerCase(Locale.ROOT), UUID.fromString(e.getKey()));
            } catch (IllegalArgumentException ex) {
                PluginLog.warn(logger, "YAML malformed UUID in players section", ex);
            }
        }
    }

    @Override
    public boolean testConnection() {
        lock.readLock().lock();
        try {
            return file.exists() && file.canWrite();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override public StorageType type() { return StorageType.YAML; }

    @Override public void close() { /* flat file - nothing to close */ }

    @SuppressWarnings("unchecked")
    private Map<String, Object> sectionForWrite(String name) {
        Object existing = root.get(name);
        if (existing instanceof Map<?, ?> m) {
            return (Map<String, Object>) m;
        }
        Map<String, Object> created = new HashMap<>();
        root.put(name, created);
        return created;
    }

    /** Read-only section lookup safe under {@link ReadWriteLock#readLock()} (never mutates {@link #root}). */
    @SuppressWarnings("unchecked")
    private Map<String, Object> sectionOrNull(String name) {
        Object existing = root.get(name);
        return existing instanceof Map<?, ?> m ? (Map<String, Object>) m : null;
    }

    /**
     * Writes to a sibling temp file, fsyncs to disk, and moves over {@link #file}
     * (preferring {@code ATOMIC_MOVE} and falling back to {@code REPLACE_EXISTING}
     * when the filesystem doesn't support atomic move).
     */
    private void persist() throws IOException {
        Path parent = file.getParentFile().toPath();
        Path tmp = Files.createTempFile(parent, file.getName() + ".", ".tmp");
        try {
            try (FileOutputStream fos = new FileOutputStream(tmp.toFile());
                 OutputStreamWriter writer = new OutputStreamWriter(fos, StandardCharsets.UTF_8)) {
                yaml.dump(root, writer);
                writer.flush();
                fos.getChannel().force(true);
            }
            try {
                Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, file.toPath(), StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException | RuntimeException e) {
            try {
                Files.deleteIfExists(tmp);
            } catch (IOException cleanupEx) {
                e.addSuppressed(cleanupEx);
            }
            if (e instanceof IOException io) throw io;
            throw new IOException("YAML serialization failed: " + e.getMessage(), e);
        }
    }

    private static void restoreEntry(Map<String, Object> section, String key, Object previous) {
        if (previous == null) section.remove(key);
        else section.put(key, previous);
    }

    // -----------------------------------------------------------------------
    // Single-lock combined read
    // -----------------------------------------------------------------------

    @Override
    public StoredPlayerData loadStoredData(UUID uuid, String server) {
        lock.readLock().lock();
        try {
            return new StoredPlayerData(
                    readCustomScaleLocked(uuid),
                    readGenderKeyLocked(uuid),
                    readGrowthTimeSecondsLocked(uuid),
                    readPlayTimeLocked(uuid, server)
            );
        } finally {
            lock.readLock().unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Custom scale
    // -----------------------------------------------------------------------

    @Override
    public Double getCustomScale(UUID uuid) {
        lock.readLock().lock();
        try {
            return readCustomScaleLocked(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    private Double readCustomScaleLocked(UUID uuid) {
        Map<?, ?> entry = entry(sectionOrNull("scales"), uuid);
        if (entry == null || !Boolean.TRUE.equals(entry.get("valid"))) return null;
        Object v = entry.get("value");
        return v instanceof Number n ? n.doubleValue() : null;
    }

    @Override
    public boolean setCustomScale(UUID uuid, double scale) {
        if (!Double.isFinite(scale)) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> scales = sectionForWrite("scales");
            String key = uuid.toString();
            Object previous = scales.get(key);
            Map<String, Object> entry = newEntry();
            entry.put("value", scale);
            entry.put("valid", true);
            scales.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(scales, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML setCustomScale", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public boolean removeCustomScale(UUID uuid) {
        lock.writeLock().lock();
        try {
            Map<String, Object> scales = sectionForWrite("scales");
            String key = uuid.toString();
            Map<?, ?> existing = entry(scales, key);
            if (existing == null) return true;
            Map<String, Object> updated = new HashMap<>();
            existing.forEach((k, v) -> updated.put(String.valueOf(k), v));
            updated.put("valid", false);
            Object previous = scales.put(key, updated);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(scales, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML removeCustomScale", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Gender
    // -----------------------------------------------------------------------

    @Override
    public String getGenderKey(UUID uuid) {
        lock.readLock().lock();
        try {
            return readGenderKeyLocked(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    private String readGenderKeyLocked(UUID uuid) {
        Map<?, ?> entry = entry(sectionOrNull("genders"), uuid);
        if (entry == null || !Boolean.TRUE.equals(entry.get("valid"))) return null;
        Object v = entry.get("value");
        return v != null ? String.valueOf(v) : null;
    }

    @Override
    public boolean setGenderKey(UUID uuid, String genderKey) {
        if (genderKey == null || genderKey.isBlank()) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> genders = sectionForWrite("genders");
            String key = uuid.toString();
            Object previous = genders.get(key);
            Map<String, Object> entry = newEntry();
            entry.put("value", genderKey.toLowerCase(Locale.ROOT));
            entry.put("valid", true);
            genders.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(genders, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML setGenderKey", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Growth time
    // -----------------------------------------------------------------------

    @Override
    public Long getGrowthTimeSeconds(UUID uuid) {
        lock.readLock().lock();
        try {
            return readGrowthTimeSecondsLocked(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    private Long readGrowthTimeSecondsLocked(UUID uuid) {
        Map<?, ?> entry = entry(sectionOrNull("growth-times"), uuid);
        if (entry == null || !Boolean.TRUE.equals(entry.get("valid"))) return null;
        Object v = entry.get("value");
        return v instanceof Number n ? n.longValue() : null;
    }

    @Override
    public boolean setGrowthTimeSeconds(UUID uuid, long seconds) {
        lock.writeLock().lock();
        try {
            Map<String, Object> times = sectionForWrite("growth-times");
            String key = uuid.toString();
            Object previous = times.get(key);
            Map<String, Object> entry = newEntry();
            entry.put("value", seconds);
            entry.put("valid", true);
            times.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(times, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML setGrowthTimeSeconds", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Playtime tracking
    // -----------------------------------------------------------------------

    @Override
    public PlayTime getPlayTime(UUID uuid, String server) {
        lock.readLock().lock();
        try {
            return readPlayTimeLocked(uuid, server);
        } finally {
            lock.readLock().unlock();
        }
    }

    private PlayTime readPlayTimeLocked(UUID uuid, String server) {
        Map<?, ?> entry = entry(sectionOrNull("playtimes"), playtimeKey(uuid, server));
        if (entry == null) return null;
        return new PlayTime(longOf(entry, "first"), longOf(entry, "last"), longOf(entry, "total"), (int) longOf(entry, "sessions"));
    }

    @Override
    public boolean recordJoin(UUID uuid, String server, long nowEpochSeconds) {
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            String key = playtimeKey(uuid, server);
            Map<?, ?> existing = entry(playtimes, key);
            Object previous = playtimes.get(key);

            Map<String, Object> entry = newEntry();
            entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
            entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
            entry.put("total", existing != null ? longOf(existing, "total") : 0L);
            entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") + 1 : 1);
            playtimes.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(playtimes, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML recordJoin", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public boolean checkpointPlayTime(UUID uuid, String server, long deltaSeconds, long nowEpochSeconds) {
        long safeDelta = Math.max(0L, deltaSeconds);
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            String key = playtimeKey(uuid, server);
            Map<?, ?> existing = entry(playtimes, key);
            if (existing == null) return true; // mirror SQL UPDATE-only semantics
            Object previous = playtimes.get(key);

            Map<String, Object> entry = newEntry();
            entry.put("first", longOf(existing, "first"));
            entry.put("last", Math.max(longOf(existing, "last"), nowEpochSeconds));
            entry.put("total", longOf(existing, "total") + safeDelta);
            entry.put("sessions", (int) longOf(existing, "sessions"));
            playtimes.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(playtimes, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML checkpointPlayTime", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            String key = playtimeKey(uuid, server);
            Map<?, ?> existing = entry(playtimes, key);
            Object previous = playtimes.get(key);

            Map<String, Object> entry = newEntry();
            entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
            entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
            entry.put("total", (existing != null ? longOf(existing, "total") : 0L) + secondsToAdd);
            entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") : 0);
            playtimes.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(playtimes, key, previous);
                throw e;
            }
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML addPlayTime", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public int addPlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid,
                                String server, long nowEpochSeconds) {
        if (secondsByUuid.isEmpty()) return 0;
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            Map<String, Object> players = sectionForWrite("players");
            Map<String, Object> prevPlaytimes = new HashMap<>(playtimes);
            Map<String, Object> prevPlayers = new HashMap<>(players);

            int persisted = 0;
            for (Map.Entry<UUID, Long> item : secondsByUuid.entrySet()) {
                long sec = item.getValue();
                if (sec <= 0) continue;
                UUID uuid = item.getKey();
                String key = playtimeKey(uuid, server);
                Map<?, ?> existing = entry(playtimes, key);

                Map<String, Object> entry = newEntry();
                entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
                entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
                entry.put("total", (existing != null ? longOf(existing, "total") : 0L) + sec);
                entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") : 0);
                playtimes.put(key, entry);

                String name = namesByUuid != null ? namesByUuid.get(uuid) : null;
                if (name != null && !name.isBlank()) {
                    Map<?, ?> playerEntry = entry(players, uuid);
                    if (playerEntry == null || playerEntry.get("username") == null) {
                        Map<String, Object> updated = newEntry();
                        updated.put("username", name);
                        players.put(uuid.toString(), updated);
                    }
                }
                persisted++;
            }
            if (persisted == 0) return 0;
            try {
                persist();
                rebuildUsernameIndex();
                return persisted;
            } catch (IOException e) {
                root.put("playtimes", prevPlaytimes);
                root.put("players", prevPlayers);
                rebuildUsernameIndex();
                throw e;
            }
        } catch (IOException e) {
            PluginLog.error(logger, "YAML addPlayTimeBatch", e);
            return 0;
        } finally {
            lock.writeLock().unlock();
        }
    }

    // -----------------------------------------------------------------------
    // Player identity
    // -----------------------------------------------------------------------

    @Override
    public boolean upsertUsername(UUID uuid, String username) {
        if (username == null || username.isBlank()) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> players = sectionForWrite("players");
            String key = uuid.toString();
            String lower = username.toLowerCase(Locale.ROOT);

            UUID previousOwner = usernameIndex.get(lower);
            String previousOwnerKey = previousOwner != null && !previousOwner.equals(uuid) ? previousOwner.toString() : null;
            Object previousOwnerEntry = previousOwnerKey != null ? players.get(previousOwnerKey) : null;
            Object previousSelfEntry = players.get(key);

            if (previousOwnerKey != null && previousOwnerEntry instanceof Map<?, ?> other) {
                Map<String, Object> copy = new HashMap<>();
                other.forEach((ok, ov) -> copy.put(String.valueOf(ok), ov));
                copy.put("username", null);
                players.put(previousOwnerKey, copy);
            }

            Map<String, Object> entry = newEntry();
            entry.put("username", username);
            players.put(key, entry);
            try {
                persist();
            } catch (IOException e) {
                restoreEntry(players, key, previousSelfEntry);
                if (previousOwnerKey != null) restoreEntry(players, previousOwnerKey, previousOwnerEntry);
                throw e;
            }

            if (previousSelfEntry instanceof Map<?, ?> selfMap && selfMap.get("username") != null) {
                String oldSelfName = String.valueOf(selfMap.get("username")).toLowerCase(Locale.ROOT);
                usernameIndex.remove(oldSelfName, uuid);
            }
            usernameIndex.put(lower, uuid);
            return true;
        } catch (IOException e) {
            PluginLog.error(logger, "YAML upsertUsername", e);
            return false;
        } finally {
            lock.writeLock().unlock();
        }
    }

    @Override
    public String getUsername(UUID uuid) {
        lock.readLock().lock();
        try {
            Map<?, ?> entry = entry(sectionOrNull("players"), uuid);
            Object v = entry != null ? entry.get("username") : null;
            return v != null ? String.valueOf(v) : null;
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public UUID findUuidByUsername(String username) {
        if (username == null || username.isBlank()) return null;
        lock.readLock().lock();
        try {
            return usernameIndex.get(username.toLowerCase(Locale.ROOT));
        } finally {
            lock.readLock().unlock();
        }
    }

    private String playtimeKey(UUID uuid, String server) {
        return server.isEmpty() ? uuid.toString() : uuid + ":" + server;
    }

    private long longOf(Map<?, ?> entry, String key) {
        Object v = entry.get(key);
        return v instanceof Number n ? n.longValue() : 0L;
    }

    private Map<?, ?> entry(Map<String, Object> section, UUID uuid) {
        return entry(section, uuid.toString());
    }

    private Map<?, ?> entry(Map<String, Object> section, String key) {
        if (section == null) return null;
        Object v = section.get(key);
        return v instanceof Map<?, ?> m ? m : null;
    }

    private Map<String, Object> newEntry() {
        return new HashMap<>();
    }
}
