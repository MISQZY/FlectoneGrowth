package org.misqzy.flectonegrowth.bukkit.config;

import org.bukkit.plugin.java.JavaPlugin;
import org.misqzy.flectonegrowth.bukkit.integration.FlectonePulseServerIdResolver;
import org.misqzy.flectonegrowth.common.config.ConfigView;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.UUID;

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

    /** Escapes a single-quoted YAML scalar value (doubling {@code '} to {@code ''}). */
    static String yamlSingleQuoted(String value) {
        return "'" + value.replace("'", "''") + "'";
    }

    /** Replaces an existing top-level {@code server:} line if there is one, otherwise inserts one at the top (atomic write). */
    private static void persist(JavaPlugin plugin, String serverId) {
        String safeId = sanitize(serverId);
        if (safeId.isEmpty()) return;
        File configFile = new File(plugin.getDataFolder(), "config.yml");
        Path tmp = null;
        try {
            Path configPath = configFile.toPath();
            List<String> lines = Files.readAllLines(configPath, StandardCharsets.UTF_8);
            List<String> updated = new ArrayList<>(lines.size() + 1);
            String renderedLine = "server: " + yamlSingleQuoted(safeId);
            boolean replaced = false;

            for (String line : lines) {
                if (!replaced && line.matches("^server:\\s*.*$")) {
                    updated.add(renderedLine);
                    replaced = true;
                } else {
                    updated.add(line);
                }
            }
            if (!replaced) updated.add(0, renderedLine);

            tmp = Files.createTempFile(configPath.getParent(), configFile.getName() + ".", ".tmp");
            Files.write(tmp, updated, StandardCharsets.UTF_8);
            try {
                Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, configPath, StandardCopyOption.REPLACE_EXISTING);
            }
            plugin.getLogger().info("Saved server id \"" + safeId + "\" to config.yml");
        } catch (IOException e) {
            if (tmp != null) {
                try {
                    Files.deleteIfExists(tmp);
                } catch (IOException cleanupEx) {
                    e.addSuppressed(cleanupEx);
                }
            }
            org.misqzy.flectonegrowth.common.log.PluginLog.error(plugin.getLogger(), "Saving server id to config.yml", e);
        }
    }
}
