package org.misqzy.flectonegrowth.common.storage;

import org.misqzy.flectonegrowth.common.domain.PlayTime;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * Backend-agnostic snapshot of every persisted player record in a {@link Storage},
 * used to migrate all data cleanly between storage engines (YAML, H2, MySQL, MariaDB).
 */
public record StorageSnapshot(List<PlayerRecord> players) {

    public StorageSnapshot {
        players = players == null ? List.of() : List.copyOf(players);
    }

    public record PlayerRecord(
            UUID uuid,
            String username,
            Double customScale,
            String genderKey,
            Long growthSeconds,
            Map<String, PlayTime> playtimes
    ) {
        public PlayerRecord {
            playtimes = playtimes == null ? Map.of() : Map.copyOf(playtimes);
        }
    }

    public int totalPlaytimeBuckets() {
        int count = 0;
        for (PlayerRecord record : players) {
            count += record.playtimes().size();
        }
        return count;
    }
}
