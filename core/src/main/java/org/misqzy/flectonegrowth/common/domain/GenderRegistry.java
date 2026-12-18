package org.misqzy.flectonegrowth.common.domain;

import org.misqzy.flectonegrowth.common.config.ConfigView;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Function;

/**
 * Parses and resolves the configured gender types. Platform-agnostic: it
 * only depends on {@link ConfigView}, never on a Bukkit/Velocity config type.
 */
public final class GenderRegistry {

    /** Vanilla Minecraft attribute scale bounds ({@code minecraft:scale} / {@code generic.scale}). */
    public static final double MIN_VALID_SCALE = 0.0625;
    public static final double MAX_VALID_SCALE = 16.0;
    /** Fallback "female" max-scale factor (relative to {@code globalMaxScale}) used only when no {@code types} section is configured at all. */
    private static final double DEFAULT_FEMALE_SCALE_FACTOR = 0.9;

    private final boolean enabled;
    private final double globalMaxScale;
    private final Map<String, Gender> byKey = new LinkedHashMap<>();
    private final Map<String, Gender> byAlias = new HashMap<>();
    private final Gender defaultGender;

    public GenderRegistry(ConfigView genderConfig, double globalMaxScale) {
        this.globalMaxScale = sanitizeScale(globalMaxScale, 1.0);
        this.enabled = genderConfig.getBoolean("enabled", true);

        String defaultKey = genderConfig.getString("default", Gender.DEFAULT_KEY).trim().toLowerCase(Locale.ROOT);

        Map<String, List<String>> pendingAliases = new LinkedHashMap<>();
        ConfigView types = genderConfig.getSection("types");
        if (types != null) {
            for (String key : types.keys()) {
                ConfigView entry = types.getSection(key);
                if (entry == null) continue;
                String normalizedKey = key.trim().toLowerCase(Locale.ROOT);
                if (normalizedKey.isEmpty() || normalizedKey.length() > 32) continue;

                double maxScale = sanitizeScale(entry.getDouble("max-scale", this.globalMaxScale), this.globalMaxScale);
                Gender gender = new Gender(normalizedKey, maxScale);
                byKey.put(normalizedKey, gender);
                byAlias.put(normalizedKey, gender);
                pendingAliases.put(normalizedKey, entry.getStringList("aliases"));
            }
        }

        // Register aliases in a second pass with putIfAbsent so an alias on a later
        // gender can never hijack another gender's primary key, resolving against the final byKey entry.
        for (Map.Entry<String, List<String>> pair : pendingAliases.entrySet()) {
            Gender target = byKey.get(pair.getKey());
            if (target == null) continue;
            for (String alias : pair.getValue()) {
                if (alias == null) continue;
                String normalized = alias.trim().toLowerCase(Locale.ROOT);
                if (!normalized.isEmpty()) {
                    byAlias.putIfAbsent(normalized, target);
                }
            }
        }

        if (byKey.isEmpty()) {
            register(new Gender("male", this.globalMaxScale), List.of("m"));
            register(new Gender("female", sanitizeScale(this.globalMaxScale * DEFAULT_FEMALE_SCALE_FACTOR, this.globalMaxScale)), List.of("f"));
        }

        Gender resolved = byKey.get(defaultKey);
        defaultGender = resolved != null ? resolved : byKey.values().iterator().next();
    }

    private static double sanitizeScale(double value, double fallback) {
        double candidate = (Double.isFinite(value) && value > 0.0) ? value : fallback;
        return Math.max(MIN_VALID_SCALE, Math.min(MAX_VALID_SCALE, candidate));
    }

    private void register(Gender gender, List<String> aliases) {
        byKey.put(gender.key(), gender);
        byAlias.put(gender.key(), gender);
        for (String alias : aliases) {
            if (alias == null) continue;
            String normalized = alias.trim().toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty()) byAlias.putIfAbsent(normalized, gender);
        }
    }

    public boolean isEnabled() {
        return enabled;
    }

    public Gender getDefault() {
        return defaultGender;
    }

    public Collection<Gender> all() {
        return Collections.unmodifiableCollection(byKey.values());
    }

    public Gender resolve(String input) {
        if (input == null) return defaultGender;
        Gender g = byAlias.get(input.trim().toLowerCase(Locale.ROOT));
        return g != null ? g : defaultGender;
    }

    public double getMaxScaleFor(Gender gender) {
        if (!enabled || gender == null) return globalMaxScale;
        Gender current = byKey.get(gender.key());
        return sanitizeScale((current != null ? current : gender).maxScale(), globalMaxScale);
    }

    public boolean isGenderInput(String value) {
        return value != null && byAlias.containsKey(value.trim().toLowerCase(Locale.ROOT));
    }

    /** @param messageLookup a lookup that returns {@code null} for an undefined key (e.g. {@code Messages::rawOrNull}), not a visible placeholder string - otherwise that placeholder would render as-is instead of falling back to {@code gender.key()}. */
    public String resolveDisplayName(Gender gender, Function<String, String> messageLookup) {
        Gender effective = gender != null ? gender : defaultGender;
        String raw = messageLookup.apply("gender.display." + effective.key());
        return raw != null ? raw : effective.key();
    }
}
