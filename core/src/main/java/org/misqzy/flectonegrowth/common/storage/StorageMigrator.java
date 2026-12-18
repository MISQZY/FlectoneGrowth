package org.misqzy.flectonegrowth.common.storage;

import java.util.Objects;

/**
 * Exports every player record (username, custom scale, gender, growth time,
 * and all per-server playtime buckets) from one {@link Storage} backend and
 * idempotently imports them into another.
 */
public final class StorageMigrator {

    public record Result(int playersMigrated, int playtimeBucketsMigrated) {}

    private StorageMigrator() {}

    public static Result migrate(Storage source, Storage target) {
        Objects.requireNonNull(source, "source");
        Objects.requireNonNull(target, "target");
        StorageSnapshot snapshot = source.exportAll();
        if (snapshot == null) {
            throw new IllegalStateException("Failed to export data from " + source.type() + " storage.");
        }
        int imported = target.importSnapshot(snapshot);
        if (imported < 0) {
            throw new IllegalStateException("Failed to import snapshot into " + target.type() + " storage.");
        }
        return new Result(imported, snapshot.totalPlaytimeBuckets());
    }
}
