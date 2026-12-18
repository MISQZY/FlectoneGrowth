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
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;
import java.util.logging.Logger;

/**
 * Flat-file storage using plain SnakeYAML (no Bukkit {@code FileConfiguration}
 * dependency), so it can run unmodified on any platform module.
 *
 * <p>Individual mutations update the in-memory tree under a short write lock and
 * coalesce disk writes through a single daemon flush thread (default 2 seconds)
 * so bursts of joins, checkpoints, or commands do not serialize and {@code fsync}
 * the entire file on every call. Disk I/O runs on a snapshot taken under a short
 * read lock without holding the write lock, and {@link #close()} performs a
 * final synchronous {@link #flush()} before shutting down.</p>
 */
public final class YamlStorage implements Storage {

    /** 50 MB code-point limit so large servers don't crash on SnakeYAML's 3 MB default. */
    private static final int MAX_YAML_CODE_POINTS = 50 * 1024 * 1024;
    /** Default debounce window for coalescing rapid in-memory mutations onto disk. */
    static final long DEFAULT_FLUSH_DELAY_MILLIS = 2_000L;

    private final Logger logger;
    private final File file;
    private final long flushDelayMillis;
    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    /** Serializes disk writes and SnakeYAML dump access; never acquired while holding {@link #lock}. */
    private final Object ioLock = new Object();
    private final Yaml yaml;

    private final AtomicBoolean dirty = new AtomicBoolean(false);
    private final AtomicBoolean flushScheduled = new AtomicBoolean(false);
    private final AtomicLong persistCount = new AtomicLong();
    private volatile boolean closed;
    private volatile ScheduledExecutorService flushExecutor;

    private Map<String, Object> root = new HashMap<>();
    /** O(1) lowercase username -> UUID index, always mutated/read under {@link #lock}. */
    private final Map<String, UUID> usernameIndex = new HashMap<>();

    public YamlStorage(Logger logger, File dataFolder) {
        this(logger, dataFolder, DEFAULT_FLUSH_DELAY_MILLIS);
    }

    YamlStorage(Logger logger, File dataFolder, long flushDelayMillis) {
        this.logger = logger;
        this.file = new File(new File(dataFolder, "data"), "player_data.yml");
        this.flushDelayMillis = Math.max(0L, flushDelayMillis);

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
            return file.isFile() && file.canWrite();
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override public StorageType type() { return StorageType.YAML; }

    /**
     * Persists any pending in-memory mutations immediately via {@link AtomicFiles#writeUtf8}.
     * Safe to call from any thread; never holds {@link #lock} during disk I/O.
     */
    public boolean flush() {
        synchronized (ioLock) {
            // Clear flushScheduled BEFORE checking dirty so a concurrent markDirty()
            // that sets dirty=true after our CAS is guaranteed to schedule a follow-up.
            flushScheduled.set(false);
            if (!dirty.compareAndSet(true, false)) {
                return true;
            }
            Map<String, Object> snapshot;
            lock.readLock().lock();
            try {
                snapshot = deepCopyRootLocked();
            } finally {
                lock.readLock().unlock();
            }
            try {
                AtomicFiles.writeUtf8(file.toPath(), writer -> yaml.dump(snapshot, writer));
                persistCount.incrementAndGet();
                return true;
            } catch (IOException e) {
                dirty.set(true);
                PluginLog.error(logger, "YAML flush", e);
                return false;
            }
        }
    }

    long persistCount() {
        return persistCount.get();
    }

    @Override
    public void close() {
        closed = true;
        ScheduledExecutorService exec = flushExecutor;
        if (exec != null) {
            exec.shutdown();
            try {
                if (!exec.awaitTermination(5, TimeUnit.SECONDS)) {
                    exec.shutdownNow();
                }
            } catch (InterruptedException e) {
                exec.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
        // Final synchronous flush so no debounced mutation is ever lost on shutdown/reload.
        while (dirty.get()) {
            if (!flush()) break;
        }
    }

    /** Schedules a debounced flush (or flushes synchronously when debounce is disabled or storage is closed). */
    private boolean scheduleOrFlush() {
        if (flushDelayMillis <= 0L || closed) {
            return flush();
        }
        if (!flushScheduled.compareAndSet(false, true)) {
            return true;
        }
        ScheduledExecutorService exec = ensureFlushExecutor();
        try {
            exec.schedule(this::flush, flushDelayMillis, TimeUnit.MILLISECONDS);
            return true;
        } catch (RejectedExecutionException ignored) {
            flushScheduled.set(false);
            return flush();
        }
    }

    private ScheduledExecutorService ensureFlushExecutor() {
        ScheduledExecutorService exec = flushExecutor;
        if (exec != null) return exec;
        synchronized (this) {
            exec = flushExecutor;
            if (exec != null) return exec;
            exec = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "FlectoneGrowth-YamlFlush");
                t.setDaemon(true);
                return t;
            });
            flushExecutor = exec;
            return exec;
        }
    }

    /** Deep-copies the 2-level section/entry tree under {@link ReadWriteLock#readLock()} for lock-free disk dumping. */
    private Map<String, Object> deepCopyRootLocked() {
        Map<String, Object> rootCopy = new HashMap<>(root.size() * 2 + 1);
        for (Map.Entry<String, Object> sectionEntry : root.entrySet()) {
            Object val = sectionEntry.getValue();
            if (val instanceof Map<?, ?> sectionMap) {
                Map<String, Object> sectionCopy = new HashMap<>(sectionMap.size() * 2 + 1);
                for (Map.Entry<?, ?> item : sectionMap.entrySet()) {
                    String k = String.valueOf(item.getKey());
                    Object itemVal = item.getValue();
                    if (itemVal instanceof Map<?, ?> leafMap) {
                        Map<String, Object> leafCopy = new HashMap<>(leafMap.size() * 2 + 1);
                        leafMap.forEach((lk, lv) -> leafCopy.put(String.valueOf(lk), lv));
                        sectionCopy.put(k, leafCopy);
                    } else {
                        sectionCopy.put(k, itemVal);
                    }
                }
                rootCopy.put(sectionEntry.getKey(), sectionCopy);
            } else {
                rootCopy.put(sectionEntry.getKey(), val);
            }
        }
        return rootCopy;
    }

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
            Map<String, Object> entry = newEntry();
            entry.put("value", scale);
            entry.put("valid", true);
            scales.put(uuid.toString(), entry);
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return scheduleOrFlush();
    }

    @Override
    public boolean removeCustomScale(UUID uuid) {
        boolean changed = false;
        lock.writeLock().lock();
        try {
            Map<String, Object> scales = sectionForWrite("scales");
            String key = uuid.toString();
            Map<?, ?> existing = entry(scales, key);
            if (existing == null) return true;
            Map<String, Object> updated = new HashMap<>();
            existing.forEach((k, v) -> updated.put(String.valueOf(k), v));
            updated.put("valid", false);
            scales.put(key, updated);
            dirty.set(true);
            changed = true;
        } finally {
            lock.writeLock().unlock();
        }
        return !changed || scheduleOrFlush();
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
        String safeGender = BaseSqlStorage.sanitizeGenderKey(genderKey);
        if (safeGender == null) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> genders = sectionForWrite("genders");
            Map<String, Object> entry = newEntry();
            entry.put("value", safeGender);
            entry.put("valid", true);
            genders.put(uuid.toString(), entry);
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return scheduleOrFlush();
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
            Map<String, Object> entry = newEntry();
            entry.put("value", seconds);
            entry.put("valid", true);
            times.put(uuid.toString(), entry);
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return scheduleOrFlush();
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

            Map<String, Object> entry = newEntry();
            entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
            entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
            entry.put("total", existing != null ? longOf(existing, "total") : 0L);
            entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") + 1 : 1);
            playtimes.put(key, entry);
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return scheduleOrFlush();
    }

    @Override
    public boolean checkpointPlayTime(UUID uuid, String server, long deltaSeconds, long nowEpochSeconds) {
        long safeDelta = Math.max(0L, deltaSeconds);
        boolean changed = false;
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            String key = playtimeKey(uuid, server);
            Map<?, ?> existing = entry(playtimes, key);
            if (existing == null) return true; // mirror SQL UPDATE-only semantics

            Map<String, Object> entry = newEntry();
            entry.put("first", longOf(existing, "first"));
            entry.put("last", Math.max(longOf(existing, "last"), nowEpochSeconds));
            entry.put("total", longOf(existing, "total") + safeDelta);
            entry.put("sessions", (int) longOf(existing, "sessions"));
            playtimes.put(key, entry);
            dirty.set(true);
            changed = true;
        } finally {
            lock.writeLock().unlock();
        }
        return !changed || scheduleOrFlush();
    }

    @Override
    public boolean addPlayTime(UUID uuid, String server, long secondsToAdd, long nowEpochSeconds) {
        if (secondsToAdd <= 0) return false;
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            String key = playtimeKey(uuid, server);
            Map<?, ?> existing = entry(playtimes, key);

            Map<String, Object> entry = newEntry();
            entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
            entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
            entry.put("total", (existing != null ? longOf(existing, "total") : 0L) + secondsToAdd);
            entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") : 0);
            playtimes.put(key, entry);
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return scheduleOrFlush();
    }

    @Override
    public int mergePlayTimeBatch(Map<UUID, Long> secondsByUuid, Map<UUID, String> namesByUuid,
                                  String server, long nowEpochSeconds) {
        if (secondsByUuid == null || secondsByUuid.isEmpty()) return 0;
        int persisted = 0;
        lock.writeLock().lock();
        try {
            Map<String, Object> playtimes = sectionForWrite("playtimes");
            Map<String, Object> players = sectionForWrite("players");

            for (Map.Entry<UUID, Long> item : secondsByUuid.entrySet()) {
                Long rawSec = item.getValue();
                if (rawSec == null || rawSec <= 0L) continue;
                UUID uuid = item.getKey();
                if (uuid == null) continue;
                String key = playtimeKey(uuid, server);
                Map<?, ?> existing = entry(playtimes, key);

                Map<String, Object> entry = newEntry();
                entry.put("first", existing != null ? longOf(existing, "first") : nowEpochSeconds);
                entry.put("last", existing != null ? Math.max(longOf(existing, "last"), nowEpochSeconds) : nowEpochSeconds);
                entry.put("total", Math.max(existing != null ? longOf(existing, "total") : 0L, rawSec));
                entry.put("sessions", existing != null ? (int) longOf(existing, "sessions") : 0);
                playtimes.put(key, entry);

                String name = BaseSqlStorage.sanitizeUsername(namesByUuid != null ? namesByUuid.get(uuid) : null);
                if (name != null) {
                    Map<?, ?> playerEntry = entry(players, uuid);
                    if (playerEntry == null || playerEntry.get("username") == null) {
                        clearStaleUsernameOwner(players, uuid, name);
                        Map<String, Object> updated = newEntry();
                        updated.put("username", name);
                        players.put(uuid.toString(), updated);
                    }
                }
                persisted++;
            }
            if (persisted == 0) return 0;
            rebuildUsernameIndex();
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        // Bulk migration flushes immediately so large imports are durable as soon as the command finishes.
        return flush() ? persisted : 0;
    }

    private void clearStaleUsernameOwner(Map<String, Object> players, UUID newOwner, String username) {
        String newOwnerKey = newOwner.toString();
        for (Map.Entry<String, Object> e : players.entrySet()) {
            if (newOwnerKey.equals(e.getKey())) continue;
            if (e.getValue() instanceof Map<?, ?> other && other.get("username") != null
                    && username.equalsIgnoreCase(String.valueOf(other.get("username")))) {
                Map<String, Object> copy = new HashMap<>();
                other.forEach((ok, ov) -> copy.put(String.valueOf(ok), ov));
                copy.put("username", null);
                players.put(e.getKey(), copy);
            }
        }
    }

    // -----------------------------------------------------------------------
    // Player identity
    // -----------------------------------------------------------------------

    @Override
    public boolean upsertUsername(UUID uuid, String username) {
        String safeName = BaseSqlStorage.sanitizeUsername(username);
        if (safeName == null) return false;
        boolean changed = false;
        lock.writeLock().lock();
        try {
            Map<String, Object> players = sectionForWrite("players");
            String key = uuid.toString();
            String lower = safeName.toLowerCase(Locale.ROOT);

            UUID previousOwner = usernameIndex.get(lower);
            String previousOwnerKey = previousOwner != null && !previousOwner.equals(uuid) ? previousOwner.toString() : null;
            Object previousOwnerEntry = previousOwnerKey != null ? players.get(previousOwnerKey) : null;
            Object previousSelfEntry = players.get(key);

            // Skip redundant disk flush when the exact same username is already recorded for this UUID.
            if (previousOwnerKey == null
                    && previousSelfEntry instanceof Map<?, ?> selfMap
                    && safeName.equals(selfMap.get("username"))) {
                return true;
            }

            if (previousOwnerKey != null && previousOwnerEntry instanceof Map<?, ?> other) {
                Map<String, Object> copy = new HashMap<>();
                other.forEach((ok, ov) -> copy.put(String.valueOf(ok), ov));
                copy.put("username", null);
                players.put(previousOwnerKey, copy);
            }

            Map<String, Object> entry = newEntry();
            entry.put("username", safeName);
            players.put(key, entry);

            if (previousSelfEntry instanceof Map<?, ?> selfMap && selfMap.get("username") != null) {
                String oldSelfName = String.valueOf(selfMap.get("username")).toLowerCase(Locale.ROOT);
                usernameIndex.remove(oldSelfName, uuid);
            }
            usernameIndex.put(lower, uuid);
            dirty.set(true);
            changed = true;
        } finally {
            lock.writeLock().unlock();
        }
        return !changed || scheduleOrFlush();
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

    @Override
    public StorageSnapshot exportAll() {
        lock.readLock().lock();
        try {
            Set<UUID> allUuids = new LinkedHashSet<>();
            collectSectionUuids(sectionOrNull("players"), allUuids);
            collectSectionUuids(sectionOrNull("scales"), allUuids);
            collectSectionUuids(sectionOrNull("genders"), allUuids);
            collectSectionUuids(sectionOrNull("growth-times"), allUuids);

            Map<UUID, Map<String, PlayTime>> playtimesByUuid = new LinkedHashMap<>();
            Map<String, Object> playtimes = sectionOrNull("playtimes");
            if (playtimes != null) {
                for (Map.Entry<String, Object> e : playtimes.entrySet()) {
                    if (!(e.getValue() instanceof Map<?, ?> entry)) continue;
                    String rawKey = e.getKey();
                    int colon = rawKey.indexOf(':');
                    String uuidPart = colon >= 0 ? rawKey.substring(0, colon) : rawKey;
                    String server = colon >= 0 ? rawKey.substring(colon + 1) : "";
                    UUID uuid;
                    try {
                        uuid = UUID.fromString(uuidPart);
                    } catch (IllegalArgumentException ignored) {
                        continue;
                    }
                    allUuids.add(uuid);
                    PlayTime pt = new PlayTime(
                            longOf(entry, "first"),
                            longOf(entry, "last"),
                            longOf(entry, "total"),
                            (int) longOf(entry, "sessions"));
                    playtimesByUuid.computeIfAbsent(uuid, k -> new LinkedHashMap<>()).put(server, pt);
                }
            }

            Map<String, Object> players = sectionOrNull("players");
            List<StorageSnapshot.PlayerRecord> records = new ArrayList<>(allUuids.size());
            for (UUID uuid : allUuids) {
                Map<?, ?> playerEntry = entry(players, uuid);
                String username = playerEntry != null && playerEntry.get("username") != null
                        ? BaseSqlStorage.sanitizeUsername(String.valueOf(playerEntry.get("username")))
                        : null;
                Double scale = readCustomScaleLocked(uuid);
                String gender = readGenderKeyLocked(uuid);
                Long growthSec = readGrowthTimeSecondsLocked(uuid);
                Map<String, PlayTime> pts = playtimesByUuid.getOrDefault(uuid, Map.of());
                records.add(new StorageSnapshot.PlayerRecord(uuid, username, scale, gender, growthSec, pts));
            }
            return new StorageSnapshot(records);
        } finally {
            lock.readLock().unlock();
        }
    }

    @Override
    public int importSnapshot(StorageSnapshot snapshot) {
        if (snapshot == null || snapshot.players().isEmpty()) return 0;
        int imported = 0;
        lock.writeLock().lock();
        try {
            Map<String, Object> players = sectionForWrite("players");
            Map<String, Object> scales = sectionForWrite("scales");
            Map<String, Object> genders = sectionForWrite("genders");
            Map<String, Object> times = sectionForWrite("growth-times");
            Map<String, Object> playtimes = sectionForWrite("playtimes");

            for (StorageSnapshot.PlayerRecord rec : snapshot.players()) {
                if (rec == null || rec.uuid() == null) continue;
                UUID uuid = rec.uuid();
                String key = uuid.toString();

                String name = BaseSqlStorage.sanitizeUsername(rec.username());
                if (name != null) {
                    clearStaleUsernameOwner(players, uuid, name);
                    Map<String, Object> pEntry = newEntry();
                    pEntry.put("username", name);
                    players.put(key, pEntry);
                }

                if (rec.customScale() != null && Double.isFinite(rec.customScale())) {
                    Map<String, Object> sEntry = newEntry();
                    sEntry.put("value", rec.customScale());
                    sEntry.put("valid", true);
                    scales.put(key, sEntry);
                }

                String gender = BaseSqlStorage.sanitizeGenderKey(rec.genderKey());
                if (gender != null) {
                    Map<String, Object> gEntry = newEntry();
                    gEntry.put("value", gender);
                    gEntry.put("valid", true);
                    genders.put(key, gEntry);
                }

                if (rec.growthSeconds() != null) {
                    Map<String, Object> tEntry = newEntry();
                    tEntry.put("value", rec.growthSeconds());
                    tEntry.put("valid", true);
                    times.put(key, tEntry);
                }

                for (Map.Entry<String, PlayTime> ptEntry : rec.playtimes().entrySet()) {
                    PlayTime pt = ptEntry.getValue();
                    if (pt == null) continue;
                    String ptKey = playtimeKey(uuid, ptEntry.getKey());
                    Map<?, ?> existing = entry(playtimes, ptKey);
                    long existingFirst = existing != null ? longOf(existing, "first") : 0L;
                    long firstSeen = existingFirst > 0L
                            ? (pt.first() > 0L ? Math.min(existingFirst, pt.first()) : existingFirst)
                            : pt.first();
                    long lastSeen = existing != null ? Math.max(longOf(existing, "last"), pt.last()) : pt.last();
                    long total = existing != null ? Math.max(longOf(existing, "total"), pt.total()) : pt.total();
                    int sessions = existing != null ? Math.max((int) longOf(existing, "sessions"), pt.sessions()) : pt.sessions();

                    Map<String, Object> m = newEntry();
                    m.put("first", firstSeen);
                    m.put("last", lastSeen);
                    m.put("total", total);
                    m.put("sessions", sessions);
                    playtimes.put(ptKey, m);
                }
                imported++;
            }
            rebuildUsernameIndex();
            dirty.set(true);
        } finally {
            lock.writeLock().unlock();
        }
        return flush() ? imported : -1;
    }

    private void collectSectionUuids(Map<String, Object> section, Set<UUID> target) {
        if (section == null) return;
        for (String key : section.keySet()) {
            try {
                target.add(UUID.fromString(key));
            } catch (IllegalArgumentException ignored) {
                // Skip malformed keys
            }
        }
    }

    private String playtimeKey(UUID uuid, String server) {
        String safeServer = BaseSqlStorage.sanitizeServer(server);
        return safeServer.isEmpty() ? uuid.toString() : uuid + ":" + safeServer;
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
