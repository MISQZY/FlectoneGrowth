package org.misqzy.flectonegrowth.common.storage;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.BuildVersion;
import org.misqzy.flectonegrowth.common.domain.PlayTime;
import org.misqzy.flectonegrowth.common.domain.StoredPlayerData;
import org.testcontainers.containers.MariaDBContainer;
import org.testcontainers.containers.MySQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * End-to-end SQL verification against real MySQL 8.4 and MariaDB 11.4 instances
 * via Testcontainers. Automatically skipped when Docker is unavailable.
 */
@Testcontainers(disabledWithoutDocker = true)
class SqlStorageIntegrationTest {

    @Container
    private static final MySQLContainer<?> MYSQL = new MySQLContainer<>("mysql:8.4")
            .withDatabaseName("flectonegrowth")
            .withUsername("fg_user")
            .withPassword("fg_pass");

    @Container
    private static final MariaDBContainer<?> MARIADB = new MariaDBContainer<>("mariadb:11.4")
            .withDatabaseName("flectonegrowth")
            .withUsername("fg_user")
            .withPassword("fg_pass");

    @TempDir
    Path tmp;

    private static SqlConnectionSettings mysqlSettings(String prefix) {
        return new SqlConnectionSettings(
                MYSQL.getHost(),
                MYSQL.getFirstMappedPort(),
                MYSQL.getDatabaseName(),
                MYSQL.getUsername(),
                MYSQL.getPassword(),
                prefix,
                "useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC",
                5, 1, 15_000L, 60_000L, 120_000L
        );
    }

    private static SqlConnectionSettings mariadbSettings(String prefix) {
        return new SqlConnectionSettings(
                MARIADB.getHost(),
                MARIADB.getFirstMappedPort(),
                MARIADB.getDatabaseName(),
                MARIADB.getUsername(),
                MARIADB.getPassword(),
                prefix,
                "sslMode=disable&timezone=UTC",
                5, 1, 15_000L, 60_000L, 120_000L
        );
    }

    @Test
    void mysqlCrudIdempotentBatchMergeAndStorageMigrationToMariaDbAndYaml() {
        Logger log = Logger.getLogger("sql-integration-test");
        MySQLStorage mysql = new MySQLStorage(log, mysqlSettings("fg_it"), BuildVersion.VERSION);
        MariaDbStorage mariadb = new MariaDbStorage(log, mariadbSettings("fg_it"), BuildVersion.VERSION);
        YamlStorage yaml = new YamlStorage(log, tmp.resolve("yaml-out").toFile(), 0L);

        try {
            assertTrue(mysql.initialize());
            assertTrue(mysql.testConnection());
            assertTrue(mariadb.initialize());
            assertTrue(mariadb.testConnection());
            assertTrue(yaml.initialize());

            UUID alice = UUID.randomUUID();
            UUID bob = UUID.randomUUID();

            // Username upsert, idempotent re-upsert, and case-insensitive rename clash
            assertTrue(mysql.upsertUsername(alice, "SharedNick"));
            assertTrue(mysql.upsertUsername(alice, "SharedNick")); // no-op fast path
            assertEquals(alice, mysql.findUuidByUsername("sharednick"));

            assertTrue(mysql.upsertUsername(bob, "sharednick"));
            assertEquals(bob, mysql.findUuidByUsername("SHAREDNICK"));
            assertNull(mysql.getUsername(alice));
            assertTrue(mysql.upsertUsername(alice, "Alice"));

            // Scales, genders, growth time, playtime
            assertTrue(mysql.setCustomScale(alice, 0.84));
            assertTrue(mysql.setGenderKey(alice, "female"));
            assertTrue(mysql.setGrowthTimeSeconds(alice, 4800L));
            assertTrue(mysql.recordJoin(alice, "srv-a", 1000L));
            assertTrue(mysql.checkpointPlayTime(alice, "srv-a", 200L, 1200L));

            assertTrue(mysql.setCustomScale(bob, 0.72));
            assertTrue(mysql.removeCustomScale(bob));
            assertTrue(mysql.setGenderKey(bob, "male"));
            assertTrue(mysql.recordJoin(bob, "", 1500L));
            assertTrue(mysql.checkpointPlayTime(bob, "", 150L, 1650L));

            StoredPlayerData loadedAlice = mysql.loadStoredData(alice, "srv-a");
            assertNotNull(loadedAlice);
            assertEquals(0.84, loadedAlice.customScale(), 1e-9);
            assertEquals("female", loadedAlice.genderKey());
            assertEquals(4800L, loadedAlice.growthSeconds());
            assertEquals(200L, loadedAlice.playTime().total());
            assertEquals(1, loadedAlice.playTime().sessions());

            // Idempotent batch merge: lower value does not shrink, equal stays same, higher raises
            UUID charlie = UUID.randomUUID();
            assertEquals(2, mysql.mergePlayTimeBatch(Map.of(bob, 50L, charlie, 400L), Map.of(charlie, "Charlie"), "", 2000L));
            assertEquals(150L, mysql.getPlayTime(bob, "").total());
            assertEquals(400L, mysql.getPlayTime(charlie, "").total());
            assertEquals(charlie, mysql.findUuidByUsername("charlie"));

            assertEquals(2, mysql.mergePlayTimeBatch(Map.of(bob, 260L, charlie, 400L), Map.of(charlie, "Charlie"), "", 2100L));
            assertEquals(260L, mysql.getPlayTime(bob, "").total());
            assertEquals(400L, mysql.getPlayTime(charlie, "").total());

            // Cross-backend migration: MySQL -> MariaDB (twice for idempotency) -> YAML
            StorageMigrator.Result toMaria = StorageMigrator.migrate(mysql, mariadb);
            assertEquals(3, toMaria.playersMigrated());
            assertEquals(3, toMaria.playtimeBucketsMigrated());
            assertEquals(3, StorageMigrator.migrate(mysql, mariadb).playersMigrated());

            assertEquals("Alice", mariadb.getUsername(alice));
            assertEquals(0.84, mariadb.getCustomScale(alice), 1e-9);
            assertEquals("female", mariadb.getGenderKey(alice));
            assertEquals(4800L, mariadb.getGrowthTimeSeconds(alice));
            assertEquals(200L, mariadb.getPlayTime(alice, "srv-a").total());
            assertNull(mariadb.getCustomScale(bob));
            assertEquals(260L, mariadb.getPlayTime(bob, "").total());
            assertEquals(400L, mariadb.getPlayTime(charlie, "").total());

            StorageMigrator.Result toYaml = StorageMigrator.migrate(mariadb, yaml);
            assertEquals(3, toYaml.playersMigrated());
            assertEquals("Alice", yaml.getUsername(alice));
            assertEquals(260L, yaml.getPlayTime(bob, "").total());
            assertEquals(400L, yaml.getPlayTime(charlie, "").total());
        } finally {
            yaml.close();
            mariadb.close();
            mysql.close();
        }
    }

    @Test
    void mysqlUpgradesLegacy0210SchemaToCurrentCleanly() throws Exception {
        String prefix = "fg_mig";
        UUID playerUuid = UUID.randomUUID();
        try (Connection conn = DriverManager.getConnection(MYSQL.getJdbcUrl(), MYSQL.getUsername(), MYSQL.getPassword());
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE " + prefix + "_player (id INT AUTO_INCREMENT PRIMARY KEY, uuid VARCHAR(36) NOT NULL UNIQUE, username VARCHAR(16)) ENGINE=InnoDB");
            stmt.execute("CREATE TABLE " + prefix + "_scales (player_id INT PRIMARY KEY, scale DOUBLE NOT NULL, valid TINYINT(1) NOT NULL DEFAULT 1, FOREIGN KEY (player_id) REFERENCES " + prefix + "_player(id)) ENGINE=InnoDB");
            stmt.execute("CREATE TABLE " + prefix + "_genders (player_id INT PRIMARY KEY, gender_key VARCHAR(32) NOT NULL DEFAULT 'male', valid TINYINT(1) NOT NULL DEFAULT 1, FOREIGN KEY (player_id) REFERENCES " + prefix + "_player(id)) ENGINE=InnoDB");
            stmt.execute("CREATE TABLE " + prefix + "_growth_time (player_id INT PRIMARY KEY, growth_seconds BIGINT NOT NULL, valid TINYINT(1) NOT NULL DEFAULT 1, FOREIGN KEY (player_id) REFERENCES " + prefix + "_player(id)) ENGINE=InnoDB");
            stmt.execute("CREATE TABLE " + prefix + "_playtime (player_id INT NOT NULL, server VARCHAR(64) NOT NULL DEFAULT '', first_seen BIGINT NOT NULL, last_seen BIGINT NOT NULL, total_seconds BIGINT NOT NULL DEFAULT 0, sessions INT NOT NULL DEFAULT 0, PRIMARY KEY (player_id, server), FOREIGN KEY (player_id) REFERENCES " + prefix + "_player(id)) ENGINE=InnoDB");
            stmt.execute("CREATE TABLE " + prefix + "_schema_version (id INT PRIMARY KEY, version VARCHAR(32) NOT NULL) ENGINE=InnoDB");
            stmt.execute("INSERT INTO " + prefix + "_schema_version VALUES (1, '0.2.10')");
            stmt.execute("INSERT INTO " + prefix + "_player (uuid, username) VALUES ('" + playerUuid + "', 'OldPlayer')");
        }

        MySQLStorage upgraded = new MySQLStorage(Logger.getLogger("mysql-mig-test"), mysqlSettings(prefix), BuildVersion.VERSION);
        try {
            assertTrue(upgraded.initialize());
            assertEquals("OldPlayer", upgraded.getUsername(playerUuid));
            // 0.6.0 migration widened username from VARCHAR(16) to VARCHAR(32) for Bedrock/Floodgate names.
            assertTrue(upgraded.upsertUsername(playerUuid, ".BedrockLongGamertag_123456"));
            assertEquals(".BedrockLongGamertag_123456", upgraded.getUsername(playerUuid));
        } finally {
            upgraded.close();
        }
    }
}
