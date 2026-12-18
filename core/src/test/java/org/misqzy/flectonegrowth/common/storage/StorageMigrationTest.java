package org.misqzy.flectonegrowth.common.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.BuildVersion;
import org.misqzy.flectonegrowth.common.domain.PlayTime;

import java.nio.file.Path;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class StorageMigrationTest {

    @TempDir Path tmp;

    @Test
    void yamlToH2ToYamlRoundTripPreservesAllPlayerDataIdempotently() {
        Logger log = Logger.getLogger("storage-migration-test");
        Path yamlDir1 = tmp.resolve("yaml-src");
        Path h2Dir = tmp.resolve("h2-mid");
        Path yamlDir2 = tmp.resolve("yaml-dst");

        UUID alice = UUID.randomUUID();
        UUID bob = UUID.randomUUID();

        YamlStorage srcYaml = new YamlStorage(log, yamlDir1.toFile(), 0L);
        H2Storage h2 = new H2Storage(log, h2Dir.toFile(), BuildVersion.VERSION, "flectonegrowth");
        YamlStorage dstYaml = new YamlStorage(log, yamlDir2.toFile(), 0L);

        try {
            assertTrue(srcYaml.initialize());
            assertTrue(h2.initialize());
            assertTrue(dstYaml.initialize());

            // Seed Alice (full profile + two playtime server buckets)
            assertTrue(srcYaml.upsertUsername(alice, "Alice"));
            assertTrue(srcYaml.setCustomScale(alice, 0.87));
            assertTrue(srcYaml.setGenderKey(alice, "female"));
            assertTrue(srcYaml.setGrowthTimeSeconds(alice, 5400L));
            assertTrue(srcYaml.recordJoin(alice, "", 1000L));
            assertTrue(srcYaml.checkpointPlayTime(alice, "", 320L, 1320L));
            assertTrue(srcYaml.recordJoin(alice, "survival", 2000L));
            assertTrue(srcYaml.checkpointPlayTime(alice, "survival", 900L, 2900L));

            // Seed Bob (removed custom scale should stay null after migration)
            assertTrue(srcYaml.upsertUsername(bob, "Bob"));
            assertTrue(srcYaml.setCustomScale(bob, 0.75));
            assertTrue(srcYaml.removeCustomScale(bob));
            assertTrue(srcYaml.setGenderKey(bob, "male"));
            assertTrue(srcYaml.recordJoin(bob, "", 1500L));
            assertTrue(srcYaml.checkpointPlayTime(bob, "", 45L, 1545L));

            // 1) Migrate YAML -> H2
            StorageMigrator.Result r1 = StorageMigrator.migrate(srcYaml, h2);
            assertEquals(2, r1.playersMigrated());
            assertEquals(3, r1.playtimeBucketsMigrated());

            // Re-running YAML -> H2 must be idempotent (never doubles playtime or sessions)
            StorageMigrator.Result r1Repeat = StorageMigrator.migrate(srcYaml, h2);
            assertEquals(2, r1Repeat.playersMigrated());

            assertEquals("Alice", h2.getUsername(alice));
            assertEquals(alice, h2.findUuidByUsername("alice"));
            assertEquals(0.87, h2.getCustomScale(alice), 1e-9);
            assertEquals("female", h2.getGenderKey(alice));
            assertEquals(5400L, h2.getGrowthTimeSeconds(alice));
            PlayTime aliceGlobal = h2.getPlayTime(alice, "");
            assertNotNull(aliceGlobal);
            assertEquals(1000L, aliceGlobal.first());
            assertEquals(1320L, aliceGlobal.last());
            assertEquals(320L, aliceGlobal.total());
            assertEquals(1, aliceGlobal.sessions());
            PlayTime aliceSurvival = h2.getPlayTime(alice, "survival");
            assertNotNull(aliceSurvival);
            assertEquals(900L, aliceSurvival.total());

            assertEquals("Bob", h2.getUsername(bob));
            assertNull(h2.getCustomScale(bob));
            assertEquals("male", h2.getGenderKey(bob));
            assertEquals(45L, h2.getPlayTime(bob, "").total());

            // 2) Migrate H2 -> fresh YAML
            StorageMigrator.Result r2 = StorageMigrator.migrate(h2, dstYaml);
            assertEquals(2, r2.playersMigrated());
            assertEquals(3, r2.playtimeBucketsMigrated());

            assertEquals("Alice", dstYaml.getUsername(alice));
            assertEquals(0.87, dstYaml.getCustomScale(alice), 1e-9);
            assertEquals("female", dstYaml.getGenderKey(alice));
            assertEquals(5400L, dstYaml.getGrowthTimeSeconds(alice));
            assertEquals(320L, dstYaml.getPlayTime(alice, "").total());
            assertEquals(900L, dstYaml.getPlayTime(alice, "survival").total());

            assertEquals("Bob", dstYaml.getUsername(bob));
            assertNull(dstYaml.getCustomScale(bob));
            assertEquals("male", dstYaml.getGenderKey(bob));
            assertEquals(45L, dstYaml.getPlayTime(bob, "").total());
        } finally {
            dstYaml.close();
            h2.close();
            srcYaml.close();
        }
    }
}
