package org.misqzy.flectonegrowth.common.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;

import java.nio.file.Path;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class YamlStorageTest {

    @TempDir Path tmp;

    @Test
    void crudPlaytimeAndCaseInsensitiveRenameClash() {
        Logger log = Logger.getLogger("yaml-storage-test");
        YamlStorage storage = new YamlStorage(log, tmp.toFile());
        try {
            assertTrue(storage.initialize());
            assertTrue(storage.testConnection());

            UUID a = UUID.randomUUID();
            UUID b = UUID.randomUUID();

            assertTrue(storage.upsertUsername(a, "Steve"));
            assertEquals(a, storage.findUuidByUsername("STEVE"));

            // Player B claims "steve" -> Player A's stale name is cleared and index points to B.
            assertTrue(storage.upsertUsername(b, "steve"));
            assertEquals(b, storage.findUuidByUsername("Steve"));
            assertNull(storage.getUsername(a));

            assertTrue(storage.setCustomScale(b, 0.88));
            assertTrue(storage.setGenderKey(b, "female"));
            assertTrue(storage.setGrowthTimeSeconds(b, 7200L));
            assertTrue(storage.recordJoin(b, "", 1000L));
            assertTrue(storage.checkpointPlayTime(b, "", 120L, 1120L));
            assertTrue(storage.checkpointPlayTime(b, "", 30L, 1150L));

            StoredPlayerData data = storage.loadStoredData(b, "");
            assertNotNull(data);
            assertEquals(0.88, data.customScale());
            assertEquals("female", data.genderKey());
            assertEquals(7200L, data.growthSeconds());
            assertEquals(150L, data.playTime().total());
            assertEquals(1, data.playTime().sessions());

            // Idempotent batch merge keeps max(existing, imported) and inserts new rows with names.
            UUID c = UUID.randomUUID();
            int written = storage.mergePlayTimeBatch(Map.of(b, 50L, c, 300L), Map.of(c, "Alex"), "", 2000L);
            assertEquals(2, written);

            // Running the same migration again never doubles playtime; higher values do raise it.
            int rerun = storage.mergePlayTimeBatch(Map.of(b, 220L, c, 300L), Map.of(c, "Alex"), "", 2100L);
            assertEquals(2, rerun);

            storage.close();

            // Reopen from disk and verify everything persisted cleanly.
            YamlStorage reopened = new YamlStorage(log, tmp.toFile());
            try {
                assertTrue(reopened.initialize());
                PlayTime ptB = reopened.getPlayTime(b, "");
                PlayTime ptC = reopened.getPlayTime(c, "");
                assertEquals(220L, ptB.total());
                assertEquals(300L, ptC.total());
                assertEquals(c, reopened.findUuidByUsername("alex"));
                assertEquals(0.88, reopened.getCustomScale(b));
                assertEquals("female", reopened.getGenderKey(b));
            } finally {
                reopened.close();
            }
        } finally {
            storage.close();
        }
    }

    @Test
    void rapidMutationsCoalesceIntoSingleDiskWriteOnClose() {
        Logger log = Logger.getLogger("yaml-debounce-test");
        Path dir = tmp.resolve("coalesce");
        YamlStorage storage = new YamlStorage(log, dir.toFile(), 10_000L);
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        try {
            assertTrue(storage.initialize());
            for (int i = 0; i < 10; i++) {
                assertTrue(storage.upsertUsername(u1, "PlayerOne"));
                assertTrue(storage.setGenderKey(u1, i % 2 == 0 ? "male" : "female"));
                assertTrue(storage.setCustomScale(u2, 0.5 + i * 0.05));
            }
            assertTrue(storage.recordJoin(u1, "srv", 100L));
            assertTrue(storage.checkpointPlayTime(u1, "srv", 42L, 142L));

            // Nothing flushed to disk yet within the debounce window.
            assertEquals(0L, storage.persistCount());
        } finally {
            storage.close();
        }

        // All mutations coalesced into a single atomic disk write on close().
        assertEquals(1L, storage.persistCount());

        YamlStorage reopened = new YamlStorage(log, dir.toFile(), 0L);
        try {
            assertTrue(reopened.initialize());
            assertEquals("PlayerOne", reopened.getUsername(u1));
            assertEquals("female", reopened.getGenderKey(u1));
            assertEquals(0.95, reopened.getCustomScale(u2), 1e-9);
            assertEquals(42L, reopened.getPlayTime(u1, "srv").total());
            // Redundant identical upsertUsername does not trigger a disk write.
            assertTrue(reopened.upsertUsername(u1, "PlayerOne"));
            assertEquals(0L, reopened.persistCount());
        } finally {
            reopened.close();
        }
    }

    @Test
    void debouncedFlushPersistsAutomaticallyAfterDelay() throws InterruptedException {
        Logger log = Logger.getLogger("yaml-autoflush-test");
        Path dir = tmp.resolve("autoflush");
        YamlStorage storage = new YamlStorage(log, dir.toFile(), 80L);
        UUID uuid = UUID.randomUUID();
        try {
            assertTrue(storage.initialize());
            assertTrue(storage.setGenderKey(uuid, "female"));
            assertTrue(storage.setGrowthTimeSeconds(uuid, 1800L));

            long deadline = System.currentTimeMillis() + 3_000L;
            while (storage.persistCount() == 0L && System.currentTimeMillis() < deadline) {
                Thread.sleep(20L);
            }
            assertTrue(storage.persistCount() >= 1L, "debounced background flush should have run");
        } finally {
            storage.close();
        }

        YamlStorage reopened = new YamlStorage(log, dir.toFile(), 0L);
        try {
            assertTrue(reopened.initialize());
            assertEquals("female", reopened.getGenderKey(uuid));
            assertEquals(1800L, reopened.getGrowthTimeSeconds(uuid));
        } finally {
            reopened.close();
        }
    }
}
