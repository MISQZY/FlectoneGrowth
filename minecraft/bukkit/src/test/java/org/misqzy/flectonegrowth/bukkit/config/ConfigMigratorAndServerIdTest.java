package org.misqzy.flectonegrowth.bukkit.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.misqzy.flectonegrowth.common.config.ConfigView;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class ConfigMigratorAndServerIdTest {

    private static final Logger LOG = Logger.getLogger("config-migrator-test");

    @TempDir Path tmp;

    private static InputStream stream(String content) {
        return new ByteArrayInputStream(content.getBytes(StandardCharsets.UTF_8));
    }

    @Test
    void brokenConfigYmlDoesNotTouchOrBackUpAuxiliaryFiles() throws Exception {
        File dataDir = tmp.toFile();
        Files.writeString(tmp.resolve("config.yml"), "version: '0.5.0'\nbad: [unclosed\n", StandardCharsets.UTF_8);
        String originalGender = "enabled: true\ntypes:\n  male:\n    aliases: [m, man]\n";
        Files.writeString(tmp.resolve("gender.yml"), originalGender, StandardCharsets.UTF_8);

        Map<String, String> bundled = Map.of(
                "config.yml", "version: '0.6.1'\nlocale: 'en'\n",
                "gender.yml", "enabled: true\ntypes:\n  male:\n    aliases: [m]\n"
        );
        ConfigMigrator migrator = new ConfigMigrator(dataDir, LOG, name -> bundled.containsKey(name) ? stream(bundled.get(name)) : null);
        migrator.migrateIfNeeded();

        assertEquals(originalGender, Files.readString(tmp.resolve("gender.yml"), StandardCharsets.UTF_8));
        assertFalse(Files.exists(tmp.resolve("backups")), "No backups should be created when config.yml fails to parse");
    }

    @Test
    void unchangedGenderYmlIsNotRewrittenOnVersionBumpWhileConfigMergesMissingKeys() throws Exception {
        File dataDir = tmp.toFile();
        Files.writeString(tmp.resolve("config.yml"), "# custom comment\nversion: '0.6.0'\nlocale: 'ru'\n", StandardCharsets.UTF_8);
        String originalGender = "enabled: true\ntypes:\n  male:\n    aliases: [m, man]\n";
        Files.writeString(tmp.resolve("gender.yml"), originalGender, StandardCharsets.UTF_8);

        Map<String, String> bundled = Map.of(
                "config.yml", "version: '0.6.1'\nlocale: 'en'\nnew-key: true\n",
                "gender.yml", "enabled: true\ntypes:\n  male:\n    aliases: [m]\n"
        );
        ConfigMigrator migrator = new ConfigMigrator(dataDir, LOG, name -> bundled.containsKey(name) ? stream(bundled.get(name)) : null);
        migrator.migrateIfNeeded();

        // gender.yml had zero steps and mergeMissingKeys=false -> untouched byte-for-byte
        assertEquals(originalGender, Files.readString(tmp.resolve("gender.yml"), StandardCharsets.UTF_8));

        // config.yml merged new-key, kept locale: 'ru' and comment, and stamped 0.6.1
        String migratedConfig = Files.readString(tmp.resolve("config.yml"), StandardCharsets.UTF_8);
        assertTrue(migratedConfig.contains("# custom comment"), migratedConfig);
        ConfigView loaded = YamlFileLoader.load(tmp.resolve("config.yml").toFile());
        assertEquals("0.6.1", loaded.getString("version", ""));
        assertEquals("ru", loaded.getString("locale", ""));
        assertTrue(loaded.getBoolean("new-key", false));
    }

    @Test
    void serverIdProvisionerHandlesBomQuotedKeysAndMultilineWithoutDuplicates() throws Exception {
        Path quotedFile = tmp.resolve("quoted.yml");
        Files.writeString(quotedFile, "\uFEFF# header\n'server': ''\nlocale: 'en'\n", StandardCharsets.UTF_8);
        ServerIdProvisioner.persistToFile(quotedFile, LOG, "survival-1");

        ConfigView loadedQuoted = YamlFileLoader.load(quotedFile.toFile());
        assertEquals("survival-1", loadedQuoted.getString("server", ""));
        assertEquals("en", loadedQuoted.getString("locale", ""));

        Path multilineFile = tmp.resolve("multiline.yml");
        Files.writeString(multilineFile, "server: |\n  old-multiline\nlocale: 'ru'\n", StandardCharsets.UTF_8);
        ServerIdProvisioner.persistToFile(multilineFile, LOG, "lobby-2");

        ConfigView loadedMulti = YamlFileLoader.load(multilineFile.toFile());
        assertEquals("lobby-2", loadedMulti.getString("server", ""));
        assertEquals("ru", loadedMulti.getString("locale", ""));
    }
}
