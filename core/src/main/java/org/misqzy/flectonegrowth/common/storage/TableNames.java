package org.misqzy.flectonegrowth.common.storage;

import java.util.regex.Pattern;

/**
 * The six table names {@link AbstractSqlStorage}/{@link H2Storage} read and
 * write, each {@link #prefix} + a fixed suffix - {@code storage.database.table-prefix}
 * in config.yml, default {@code "flectonegrowth"}.
 *
 * <p>The compact constructor validates {@link #prefix} as a safe SQL identifier
 * (empty or {@code [A-Za-z][A-Za-z0-9_]{0,31}}) before normalizing it to end in
 * {@code _}, preventing SQL injection and MySQL 64-char constraint-name overflows.</p>
 */
public record TableNames(String prefix) {

    public static final String DEFAULT_PREFIX = "flectonegrowth";
    private static final Pattern VALID_PREFIX = Pattern.compile("^[A-Za-z][A-Za-z0-9_]{0,31}$");

    public TableNames {
        prefix = normalize(prefix);
    }

    public static boolean isValidPrefix(String raw) {
        if (raw == null || raw.isBlank()) return true;
        String trimmed = raw.trim();
        String base = trimmed.endsWith("_") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
        if (base.isEmpty()) return false;
        return VALID_PREFIX.matcher(base).matches();
    }

    private static String normalize(String prefix) {
        if (prefix == null || prefix.isBlank()) return "";
        String trimmed = prefix.trim();
        if (!isValidPrefix(trimmed)) {
            throw new IllegalArgumentException(
                    "Invalid SQL table-prefix '" + prefix + "': must start with a letter and contain only [A-Za-z0-9_] (max 32 chars)");
        }
        return trimmed.endsWith("_") ? trimmed : trimmed + "_";
    }

    public String scales() { return prefix + "scales"; }
    public String genders() { return prefix + "genders"; }
    public String growthTime() { return prefix + "growth_time"; }
    public String schemaVersion() { return prefix + "schema_version"; }
    public String playtime() { return prefix + "playtime"; }
    public String player() { return prefix + "player"; }
}
