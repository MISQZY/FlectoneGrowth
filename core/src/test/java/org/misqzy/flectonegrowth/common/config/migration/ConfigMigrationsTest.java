package org.misqzy.flectonegrowth.common.config.migration;

import org.junit.jupiter.api.Test;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.MappingNode;

import java.io.StringReader;
import java.io.StringWriter;

import static org.junit.jupiter.api.Assertions.*;

class ConfigMigrationsTest {

    private static MappingNode compose(String yamlText) {
        LoaderOptions loader = new LoaderOptions();
        loader.setProcessComments(true);
        return (MappingNode) new Yaml(loader).compose(new StringReader(yamlText));
    }

    private static String serialize(MappingNode node) {
        DumperOptions dumper = new DumperOptions();
        dumper.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumper.setProcessComments(true);
        StringWriter out = new StringWriter();
        new Yaml(dumper).serialize(node, out);
        return out.toString();
    }

    @Test
    void migratesLegacy010ConfigThrough011And021AndMergesMissingKeys() {
        MappingNode disk = compose("""
                config-version: 1
                plugin-version: '0.1.0'
                network:
                  sync-enabled: true
                  server: 'lobby-1'
                  blocklist:
                    - 'lobby-1'
                    - 'hub'
                """);
        MappingNode bundled = compose("""
                version: '0.3.0'
                server: ''
                locale: 'en'
                network:
                  sync-enabled: false
                  per-server: false
                  include-server: true
                """);

        ConfigMigrations.apply("config.yml", disk, bundled, "0.1.0", "0.3.0", true);

        assertFalse(YamlNodeOps.has(disk, "config-version"));
        assertFalse(YamlNodeOps.has(disk, "plugin-version"));
        assertEquals("lobby-1", YamlNodeOps.getScalarString(disk, "server"));
        assertEquals("en", YamlNodeOps.getScalarString(disk, "locale"));

        MappingNode network = YamlNodeOps.getMapping(disk, "network");
        assertNotNull(network);
        assertFalse(YamlNodeOps.has(network, "server"));
        assertFalse(YamlNodeOps.has(network, "blocklist"));
        assertEquals("false", YamlNodeOps.getScalarString(network, "per-server"));
        assertEquals("false", YamlNodeOps.getScalarString(network, "include-server"));

        // String version scalar should serialize quoted, not as !!str
        YamlNodeOps.putScalarString(disk, "version", "0.3.0");
        String rendered = serialize(disk);
        assertFalse(rendered.contains("!!str"), rendered);
        assertTrue(rendered.contains("'0.3.0'"), rendered);
    }
}
