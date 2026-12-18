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

        // Reopen from disk and verify everything persisted cleanly.
        YamlStorage reopened = new YamlStorage(log, tmp.toFile());
        assertTrue(reopened.initialize());
        PlayTime ptB = reopened.getPlayTime(b, "");
        PlayTime ptC = reopened.getPlayTime(c, "");
        assertEquals(220L, ptB.total());
        assertEquals(300L, ptC.total());
        assertEquals(c, reopened.findUuidByUsername("alex"));
    }
}
