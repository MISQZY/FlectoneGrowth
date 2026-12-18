package org.misqzy.flectonegrowth.common.domain;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.locks.ReadWriteLock;
import java.util.concurrent.locks.ReentrantReadWriteLock;

/**
 * In-memory hint for username <-> uuid lookups, backing
 * {@code GrowthEngine#resolveUuidByUsername} - a fast path only, never the
 * source of truth (that's {@code Storage}'s {@code player} table). Never
 * persisted or warmed from storage at startup: a cold cache (fresh restart,
 * or a player who hasn't rejoined since) just falls through to a DB lookup,
 * same cost as if this cache didn't exist.
 */
public final class UsernameCache {

    private static final int MAX_ENTRIES = 10_000;

    private final ReadWriteLock lock = new ReentrantReadWriteLock();
    private final Map<UUID, String> byUuid = new HashMap<>();
    private final Map<String, UUID> byLowerName = new HashMap<>();

    public void put(UUID uuid, String username) {
        if (uuid == null || username == null || username.isEmpty()) return;
        lock.writeLock().lock();
        try {
            if (byUuid.size() >= MAX_ENTRIES && !byUuid.containsKey(uuid)) {
                byUuid.clear();
                byLowerName.clear();
            }
            String lower = username.toLowerCase(Locale.ROOT);
            String previous = byUuid.put(uuid, username);
            if (previous != null && !previous.equalsIgnoreCase(username)) {
                byLowerName.remove(previous.toLowerCase(Locale.ROOT), uuid);
            }
            UUID oldOwner = byLowerName.put(lower, uuid);
            if (oldOwner != null && !oldOwner.equals(uuid)) {
                byUuid.remove(oldOwner);
            }
        } finally {
            lock.writeLock().unlock();
        }
    }

    /** Whether {@code uuid} is already known (and still the owner of the name lookup) under exactly {@code username}. */
    public boolean isCurrent(UUID uuid, String username) {
        if (uuid == null || username == null) return false;
        lock.readLock().lock();
        try {
            return username.equals(byUuid.get(uuid)) && uuid.equals(byLowerName.get(username.toLowerCase(Locale.ROOT)));
        } finally {
            lock.readLock().unlock();
        }
    }

    public void clear() {
        lock.writeLock().lock();
        try {
            byUuid.clear();
            byLowerName.clear();
        } finally {
            lock.writeLock().unlock();
        }
    }

    public String get(UUID uuid) {
        if (uuid == null) return null;
        lock.readLock().lock();
        try {
            return byUuid.get(uuid);
        } finally {
            lock.readLock().unlock();
        }
    }

    public UUID findUuid(String username) {
        if (username == null) return null;
        lock.readLock().lock();
        try {
            return byLowerName.get(username.toLowerCase(Locale.ROOT));
        } finally {
            lock.readLock().unlock();
        }
    }
}
