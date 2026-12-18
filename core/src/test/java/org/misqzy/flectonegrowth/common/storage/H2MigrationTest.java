package org.misqzy.flectonegrowth.common.storage;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaMigration;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaMigrationRunner;
import org.misqzy.flectonegrowth.common.storage.migration.SchemaMigrations;

import java.io.File;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class H2MigrationTest {

    private static final String VERSION = "0.6.1";
    private static final String PREFIX = "flectonegrowth";
    private static final String INDEX = "IDX_FLECTONEGROWTH_PLAYER_USERNAME";
    private static final Logger LOG = Logger.getLogger("h2-migration-test");

    @TempDir Path tmp;
    private H2Storage storage;

    @AfterEach
    void close() {
        if (storage != null) storage.close();
    }

    private H2Storage open(File dir) {
        storage = new H2Storage(LOG, dir, VERSION, PREFIX);
        assertTrue(storage.initialize());
        return storage;
    }

    private static Connection connect(File dir) throws SQLException {
        return DriverManager.getConnection("jdbc:h2:file:" + new File(dir, "data/database").getAbsolutePath() + ";DB_CLOSE_ON_EXIT=FALSE");
    }

    private static String query(File dir, String sql) throws SQLException {
        try (Connection c = connect(dir); Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            StringBuilder sb = new StringBuilder();
            while (rs.next()) sb.append(rs.getString(1)).append('\n');
            return sb.toString().trim();
        }
    }

    private static String indexName(File dir) throws SQLException {
        return query(dir, "SELECT INDEX_NAME FROM INFORMATION_SCHEMA.INDEXES WHERE TABLE_NAME='FLECTONEGROWTH_PLAYER' AND INDEX_NAME='" + INDEX + "'");
    }

    private static String usernameType(File dir) throws SQLException {
        return query(dir, "SELECT DATA_TYPE FROM INFORMATION_SCHEMA.COLUMNS WHERE TABLE_NAME='FLECTONEGROWTH_PLAYER' AND COLUMN_NAME='USERNAME'");
    }

    private File newDir(String name) {
        File f = tmp.resolve(name).toFile();
        assertTrue(f.mkdirs());
        return f;
    }

    // ---- fresh database ----------------------------------------------

    @Test
    void freshDatabaseIsStampedAndHasIndexAndIgnoreCaseColumn() throws Exception {
        File dir = newDir("fresh");
        open(dir);
        assertEquals(VERSION, query(dir, "SELECT version FROM flectonegrowth_schema_version"));
        assertEquals(INDEX, indexName(dir));
        assertTrue(usernameType(dir).toLowerCase().contains("ignorecase"), usernameType(dir));
    }

    @Test
    void reopeningFreshDatabaseKeepsData() {
        File dir = newDir("reopen");
        UUID u = UUID.randomUUID();
        open(dir).upsertUsername(u, "Notch");
        storage.close();
        open(dir);
        assertEquals(u, storage.findUuidByUsername("notch"));
    }

    // ---- username semantics ------------------------------------------

    @Test
    void findUuidByUsernameIsCaseInsensitive() {
        H2Storage h = open(newDir("ci"));
        UUID u = UUID.randomUUID();
        assertTrue(h.upsertUsername(u, "Notch"));
        assertEquals(u, h.findUuidByUsername("notch"));
        assertEquals(u, h.findUuidByUsername("NOTCH"));
        assertEquals(u, h.findUuidByUsername("Notch"));
        assertNull(h.findUuidByUsername("nobody"));
    }

    @Test
    void renameClashClearsTheOldOwnersName() {
        H2Storage h = open(newDir("clash"));
        UUID u1 = UUID.randomUUID(), u2 = UUID.randomUUID();
        assertTrue(h.upsertUsername(u1, "Notch"));
        assertTrue(h.upsertUsername(u2, "NOTCH"));
        assertEquals(u2, h.findUuidByUsername("notch"));
        assertNull(h.getUsername(u1));
        assertEquals("NOTCH", h.getUsername(u2));
    }

    // ---- loadStoredData vs getters -----------------------------------

    @Test
    void loadStoredDataForUnknownPlayerIsEmpty() {
        H2Storage h = open(newDir("empty"));
        assertEquals(StoredPlayerData.EMPTY, h.loadStoredData(UUID.randomUUID(), ""));
    }

    @Test
    void playerRowWithNothingSetHasAllNulls() {
        H2Storage h = open(newDir("rowonly"));
        UUID u = UUID.randomUUID();
        h.upsertUsername(u, "Steve");
        StoredPlayerData sd = h.loadStoredData(u, "");
        assertNull(sd.customScale());
        assertNull(sd.genderKey());
        assertNull(sd.growthSeconds());
        assertNull(sd.playTime());
    }

    @Test
    void loadStoredDataMatchesIndividualGetters() {
        H2Storage h = open(newDir("stored"));
        UUID u = UUID.randomUUID();
        h.upsertUsername(u, "Alex");
        assertTrue(h.setCustomScale(u, 1.5));
        assertTrue(h.setGenderKey(u, "Female"));
        assertTrue(h.setGrowthTimeSeconds(u, 99));
        h.recordJoin(u, "", 1000);
        h.recordJoin(u, "", 2000);

        StoredPlayerData sd = h.loadStoredData(u, "");
        assertEquals(1.5, sd.customScale());
        assertEquals("female", sd.genderKey());
        assertEquals(99L, sd.growthSeconds());
        assertNotNull(sd.playTime());
        assertEquals(1000, sd.playTime().first());
        assertEquals(2000, sd.playTime().last());
        assertEquals(2, sd.playTime().sessions());

        assertEquals(h.getCustomScale(u), sd.customScale());
        assertEquals(h.getGenderKey(u), sd.genderKey());
        assertEquals(h.getGrowthTimeSeconds(u), sd.growthSeconds());
    }

    @Test
    void playtimeBucketsArePerServer() {
        H2Storage h = open(newDir("buckets"));
        UUID u = UUID.randomUUID();
        h.recordJoin(u, "", 1000);
        assertNotNull(h.loadStoredData(u, "").playTime());
        assertNull(h.loadStoredData(u, "lobby").playTime());
        h.recordJoin(u, "lobby", 5000);
        assertEquals(5000, h.loadStoredData(u, "lobby").playTime().first());
        assertEquals(1000, h.loadStoredData(u, "").playTime().first());
    }

    @Test
    void removedScaleReadsAsNullEverywhere() {
        H2Storage h = open(newDir("removed"));
        UUID u = UUID.randomUUID();
        h.upsertUsername(u, "Alex");
        h.setCustomScale(u, 2.0);
        assertEquals(2.0, h.loadStoredData(u, "").customScale());
        assertTrue(h.removeCustomScale(u));
        assertNull(h.loadStoredData(u, "").customScale());
        assertNull(h.getCustomScale(u));
    }

    // ---- 0.2.10 -> 0.2.11 --------------------------------------------

    private File create0210Database(UUID o1, UUID o2) throws SQLException {
        File old = newDir("old");
        new File(old, "data").mkdirs();
        try (Connection c = connect(old); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE flectonegrowth_player (id INT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL UNIQUE, username VARCHAR(16))");
            s.execute("CREATE TABLE flectonegrowth_scales (player_id INT PRIMARY KEY, scale DOUBLE NOT NULL, valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES flectonegrowth_player(id))");
            s.execute("CREATE TABLE flectonegrowth_genders (player_id INT PRIMARY KEY, gender_key VARCHAR(32) NOT NULL DEFAULT 'male', valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES flectonegrowth_player(id))");
            s.execute("CREATE TABLE flectonegrowth_growth_time (player_id INT PRIMARY KEY, growth_seconds BIGINT NOT NULL, valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES flectonegrowth_player(id))");
            s.execute("CREATE TABLE flectonegrowth_schema_version (id INT PRIMARY KEY, version VARCHAR(32) NOT NULL)");
            s.execute("CREATE TABLE flectonegrowth_playtime (player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, PRIMARY KEY (player_id, server), FOREIGN KEY (player_id) REFERENCES flectonegrowth_player(id))");
            s.execute("INSERT INTO flectonegrowth_schema_version VALUES (1, '0.2.10')");
            s.execute("INSERT INTO flectonegrowth_player (uuid, username) VALUES ('" + o1 + "', 'MixedCase')");
            s.execute("INSERT INTO flectonegrowth_player (uuid, username) VALUES ('" + o2 + "', NULL)");
            s.execute("INSERT INTO flectonegrowth_scales VALUES (1, 2.0, TRUE)");
        }
        return old;
    }

    @Test
    void migratingA0210DatabaseKeepsDataAndAddsIndexAndIgnoreCase() throws Exception {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID();
        File old = create0210Database(o1, o2);
        assertEquals("", indexName(old));
        assertFalse(usernameType(old).toLowerCase().contains("ignorecase"));

        H2Storage h = open(old);

        assertEquals(VERSION, query(old, "SELECT version FROM flectonegrowth_schema_version"));
        assertEquals(INDEX, indexName(old));
        assertTrue(usernameType(old).toLowerCase().contains("ignorecase"), usernameType(old));
        assertEquals(o1, h.findUuidByUsername("mixedcase"));
        assertEquals(o1, h.findUuidByUsername("MIXEDCASE"));
        assertEquals(2.0, h.getCustomScale(o1));
        assertNull(h.getUsername(o2));
        String plan = query(old, "EXPLAIN SELECT uuid FROM flectonegrowth_player WHERE username = 'x'");
        assertTrue(plan.toUpperCase().contains(INDEX), plan);
    }

    @Test
    void reopeningAMigratedDatabaseIsANoOp() throws Exception {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID();
        File old = create0210Database(o1, o2);
        open(old);
        storage.close();
        open(old);
        assertEquals(o1, storage.findUuidByUsername("MixedCase"));
        assertEquals(VERSION, query(old, "SELECT version FROM flectonegrowth_schema_version"));
    }

    @Test
    void runningTheStepTwiceDirectlyIsIdempotent() throws Exception {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID();
        File old = create0210Database(o1, o2);
        open(old);
        storage.close();

        List<SchemaMigration> steps = SchemaMigrations.pending("0.2.10", VERSION);
        assertEquals(2, steps.size());
        for (SchemaMigration step : steps) {
            List<String> sql = step.statements(StorageType.H2, new TableNames(PREFIX));
            try (Connection c = connect(old)) {
                assertDoesNotThrow(() -> SchemaMigrationRunner.run(c, sql));
                assertDoesNotThrow(() -> SchemaMigrationRunner.run(c, sql));
            }
        }
        assertEquals(INDEX, indexName(old));
        open(old);
        assertEquals(o1, storage.findUuidByUsername("mixedcase"));
    }

    @Test
    void migration060WidensUsernameTo32CharsForBedrock() throws Exception {
        UUID o1 = UUID.randomUUID(), o2 = UUID.randomUUID();
        File old = create0210Database(o1, o2);
        H2Storage h = open(old);

        String bedrockName = ".BedrockPlayer1234567890";
        UUID bedrockUuid = UUID.randomUUID();
        assertTrue(h.upsertUsername(bedrockUuid, bedrockName));
        assertEquals(bedrockUuid, h.findUuidByUsername(bedrockName.toLowerCase()));
        assertEquals("32", query(old, "SELECT CHARACTER_MAXIMUM_LENGTH FROM INFORMATION_SCHEMA.COLUMNS "
                + "WHERE TABLE_NAME='FLECTONEGROWTH_PLAYER' AND COLUMN_NAME='USERNAME'"));
    }

    @Test
    void customPrefixDoesNotStealDefaultFlectoneGrowthTables() throws Exception {
        File dir = newDir("shared-prefix");
        UUID playerUuid = UUID.randomUUID();
        H2Storage primary = new H2Storage(LOG, dir, VERSION, "flectonegrowth");
        assertTrue(primary.initialize());
        assertTrue(primary.upsertUsername(playerUuid, "Steve"));
        primary.close();

        // A second server pointing at the same DB with a custom prefix must create its own tables,
        // NOT rename/hijack flectonegrowth_*.
        H2Storage secondary = new H2Storage(LOG, dir, VERSION, "survival2");
        assertTrue(secondary.initialize());
        secondary.close();

        storage = new H2Storage(LOG, dir, VERSION, "flectonegrowth");
        assertTrue(storage.initialize());
        assertEquals(playerUuid, storage.findUuidByUsername("steve"));
    }

    @Test
    void nothingIsPendingFromTheCurrentVersion() {
        assertTrue(SchemaMigrations.pending(VERSION, VERSION).isEmpty());
        assertTrue(SchemaMigrations.pending("0.6.0", "0.6.1").isEmpty());
        assertEquals(1, SchemaMigrations.pending("0.3.0", "0.6.1").size());
    }

    @Test
    void mysqlStatementsAreProducedForLatestSteps() {
        List<SchemaMigration> steps = SchemaMigrations.pending("0.2.10", VERSION);
        assertEquals(2, steps.size());
        List<String> sql0211 = steps.get(0).statements(StorageType.MYSQL, new TableNames(PREFIX));
        assertTrue(sql0211.stream().anyMatch(s -> s.toUpperCase().contains("CREATE INDEX")), sql0211.toString());
        List<String> sql060 = steps.get(1).statements(StorageType.MYSQL, new TableNames(PREFIX));
        assertTrue(sql060.stream().anyMatch(s -> s.contains("VARCHAR(32)")), sql060.toString());
        assertTrue(steps.get(1).statements(StorageType.YAML, new TableNames(PREFIX)).isEmpty());
    }

    @Test
    void checkpointAndBatchPlaytimeWorkAndClearDuplicateUsernames() {
        H2Storage h = open(newDir("batch-checkpoint"));
        UUID u1 = UUID.randomUUID();
        UUID u2 = UUID.randomUUID();
        assertTrue(h.recordJoin(u1, "srv", 1000L));
        assertTrue(h.checkpointPlayTime(u1, "srv", 120L, 1120L));
        assertEquals(120L, h.getPlayTime(u1, "srv").total());
        assertEquals(1120L, h.getPlayTime(u1, "srv").last());

        assertTrue(h.upsertUsername(u1, "SharedName"));
        int written = h.mergePlayTimeBatch(
                java.util.Map.of(u1, 30L, u2, 500L),
                java.util.Map.of(u2, "SharedName"),
                "srv",
                2000L
        );
        assertEquals(2, written);
        // u1 already has 120s > 30s -> must NOT shrink or additively double
        assertEquals(120L, h.getPlayTime(u1, "srv").total());
        assertEquals(500L, h.getPlayTime(u2, "srv").total());
        assertEquals(u2, h.findUuidByUsername("sharedname"));

        // Re-running with a higher value for u1 raises it; same value for u2 stays idempotent
        int rerun = h.mergePlayTimeBatch(
                java.util.Map.of(u1, 250L, u2, 500L),
                java.util.Map.of(u2, "SharedName"),
                "srv",
                2100L
        );
        assertEquals(2, rerun);
        assertEquals(250L, h.getPlayTime(u1, "srv").total());
        assertEquals(500L, h.getPlayTime(u2, "srv").total());
    }

    @Test
    void legacyPlayerGrowthTablesAreRenamedIntoDefaultPrefixPreservingData() throws Exception {
        File dir = newDir("legacy-rename");
        new File(dir, "data").mkdirs();
        UUID playerUuid = UUID.randomUUID();
        try (Connection c = connect(dir); Statement s = c.createStatement()) {
            s.execute("CREATE TABLE playergrowth_player (id INT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL UNIQUE, username VARCHAR_IGNORECASE(32))");
            s.execute("CREATE INDEX idx_playergrowth_player_username ON playergrowth_player (username)");
            s.execute("CREATE TABLE playergrowth_scales (player_id INT PRIMARY KEY, scale DOUBLE NOT NULL, valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES playergrowth_player(id))");
            s.execute("CREATE TABLE playergrowth_genders (player_id INT PRIMARY KEY, gender_key VARCHAR(32) NOT NULL DEFAULT 'male', valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES playergrowth_player(id))");
            s.execute("CREATE TABLE playergrowth_growth_time (player_id INT PRIMARY KEY, growth_seconds BIGINT NOT NULL, valid BOOLEAN NOT NULL DEFAULT TRUE, FOREIGN KEY (player_id) REFERENCES playergrowth_player(id))");
            s.execute("CREATE TABLE playergrowth_schema_version (id INT PRIMARY KEY, version VARCHAR(32) NOT NULL)");
            s.execute("CREATE TABLE playergrowth_playtime (player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, PRIMARY KEY (player_id, server), FOREIGN KEY (player_id) REFERENCES playergrowth_player(id))");
            s.execute("INSERT INTO playergrowth_schema_version VALUES (1, '0.6.1')");
            s.execute("INSERT INTO playergrowth_player (uuid, username) VALUES ('" + playerUuid + "', 'LegacyHero')");
            s.execute("INSERT INTO playergrowth_scales VALUES (1, 1.4, TRUE)");
        }

        H2Storage h = open(dir);
        assertEquals(playerUuid, h.findUuidByUsername("legacyhero"));
        assertEquals(1.4, h.getCustomScale(playerUuid));
    }

    @Test
    void schema027BackfillAndH2PrimaryKeySwapAreIdempotentOnRetry() throws Exception {
        File dir = newDir("retry-027");
        open(dir);
        storage.close();

        // Running 0.2.7 against an already-migrated schema (all child uuid columns dropped, PKs already swapped)
        // must cleanly skip every statement rather than injecting player into its own UNION or failing DROP PK.
        List<SchemaMigration> steps = SchemaMigrations.pending("0.2.1", "0.2.7");
        assertEquals(1, steps.size());
        List<String> sql027 = steps.get(0).statements(StorageType.H2, new TableNames(PREFIX));
        try (Connection c = connect(dir)) {
            assertDoesNotThrow(() -> SchemaMigrationRunner.run(c, sql027));
        }
    }
}
