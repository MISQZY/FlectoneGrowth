package org.misqzy.flectonegrowth.bukkit.config;

import org.bukkit.plugin.java.JavaPlugin;
import org.misqzy.flectonegrowth.common.config.ConfigView;
import org.misqzy.flectonegrowth.common.config.migration.YamlNodeOps;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.storage.AtomicFiles;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.error.YAMLException;
import org.yaml.snakeyaml.nodes.MappingNode;
import org.yaml.snakeyaml.nodes.Node;

import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;
import java.util.logging.Logger;

/**
 * Resolves this server's top-level {@code server} identifier, generating and
 * persisting a random UUID the first time the field is blank so the value
 * stays stable across restarts.
 */
public final class ServerIdProvisioner {

    /** Matches SQL {@code playtime.server VARCHAR(64)} and fits well under {@code SyncMessageCodec}'s 256-byte cap. */
    public static final int MAX_SERVER_ID_LENGTH = 64;

    private ServerIdProvisioner() {}

    /**
     * Strips control characters (including CR/LF), trims whitespace, and bounds length
     * to {@link #MAX_SERVER_ID_LENGTH} so a server id can never corrupt YAML or overflow SQL.
     */
    public static String sanitize(String raw) {
        if (raw == null) return "";
        StringBuilder sb = new StringBuilder(Math.min(raw.length(), MAX_SERVER_ID_LENGTH));
        for (int i = 0; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c < 0x20 || c == 0x7F) continue;
            sb.append(c);
        }
        String trimmed = sb.toString().trim();
        if (trimmed.length() > MAX_SERVER_ID_LENGTH) {
            trimmed = trimmed.substring(0, MAX_SERVER_ID_LENGTH).trim();
        }
        return trimmed;
    }

    public static String resolveOrGenerate(JavaPlugin plugin, ConfigView mainConfig) {
        String existing = sanitize(mainConfig.getString("server", ""));
        if (!existing.isEmpty()) return existing;

        String generated = UUID.randomUUID().toString();
        persist(plugin, generated);
        return generated;
    }

    /**
     * Writes {@code value} into {@code config.yml}'s {@code server} if it
     * differs from {@code current} - a no-op otherwise.
     */
    public static void persistIfChanged(JavaPlugin plugin, String current, String value) {
        String sanitized = sanitize(value);
        if (sanitized.isEmpty() || Objects.equals(current, sanitized)) return;
        persist(plugin, sanitized);
    }

    private static void persist(JavaPlugin plugin, String serverId) {
        Path configPath = new File(plugin.getDataFolder(), "config.yml").toPath();
        persistToFile(configPath, plugin.getLogger(), serverId);
    }

    /**
     * Rewrites the top-level {@code server} entry using SnakeYAML's comment-preserving node
     * tree and atomic fsynced move, avoiding BOM, quoted-key, duplicate-key, and multiline hazards.
     */
    static void persistToFile(Path configPath, Logger logger, String serverId) {
        String safeId = sanitize(serverId);
        if (safeId.isEmpty()) return;

        LoaderOptions loaderOptions = new LoaderOptions();
        loaderOptions.setProcessComments(true);
        loaderOptions.setAllowDuplicateKeys(false);
        loaderOptions.setMaxAliasesForCollections(50);
        loaderOptions.setNestingDepthLimit(32);

        DumperOptions dumperOptions = new DumperOptions();
        dumperOptions.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        dumperOptions.setProcessComments(true);

        Yaml composer = new Yaml(loaderOptions);
        Yaml serializer = new Yaml(dumperOptions);

        try {
            Node composed;
            try (InputStreamReader reader = new InputStreamReader(Files.newInputStream(configPath), StandardCharsets.UTF_8)) {
                composed = composer.compose(reader);
            }
            if (!(composed instanceof MappingNode root)) {
                logger.warning("Cannot save server id to " + configPath.getFileName() + ": file does not contain a YAML mapping.");
                return;
            }
            YamlNodeOps.putScalarString(root, "server", safeId);
            AtomicFiles.writeUtf8(configPath, out -> serializer.serialize(root, out));
            logger.info("Saved server id \"" + safeId + "\" to " + configPath.getFileName());
        } catch (IOException | YAMLException e) {
            PluginLog.error(logger, "Saving server id to config.yml", e);
        }
    }
}
