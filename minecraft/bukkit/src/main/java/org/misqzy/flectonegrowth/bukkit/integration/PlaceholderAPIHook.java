package org.misqzy.flectonegrowth.bukkit.integration;

import me.clip.placeholderapi.expansion.PlaceholderExpansion;
import me.clip.placeholderapi.expansion.Relational;
import org.bukkit.OfflinePlayer;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.misqzy.flectonegrowth.bukkit.BuildVersion;
import org.misqzy.flectonegrowth.bukkit.command.MigrateCommand;
import org.misqzy.flectonegrowth.common.di.FlectoneGrowthCore;
import org.misqzy.flectonegrowth.common.domain.OfflineProfile;
import org.misqzy.flectonegrowth.common.lang.TimeFormatter;
import org.misqzy.flectonegrowth.common.log.PluginLog;
import org.misqzy.flectonegrowth.common.platform.Scheduler;
import org.misqzy.flectonegrowth.common.service.GrowthEngine;
import org.misqzy.flectonegrowth.common.service.ScaleMath;

import java.io.File;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Exposes {@code %flectonegrowth_<placeholder>%} and relational
 * {@code %rel_flectonegrowth_<placeholder>%} / {@code %rel_flectonegrowth_target_<placeholder>%}
 * to other plugins. Reads online players strictly from thread-safe
 * {@link GrowthEngine#snapshotOnline} and cached client locales (never touching
 * Bukkit/NMS attributes or {@code Player#getLocale()} off-thread) and resolves
 * offline players asynchronously with TTL caching and error backoff.
 */
public final class PlaceholderAPIHook extends PlaceholderExpansion implements Relational {

    private static final List<String> PLACEHOLDERS = List.of(
            "%flectonegrowth_height%",
            "%flectonegrowth_height_full%",
            "%flectonegrowth_height_min%",
            "%flectonegrowth_height_max%",
            "%flectonegrowth_scale%",
            "%flectonegrowth_scale_min%",
            "%flectonegrowth_scale_max%",
            "%flectonegrowth_gender%",
            "%flectonegrowth_gender_key%",
            "%flectonegrowth_growth_remaining_seconds%",
            "%flectonegrowth_growth_remaining_formatted%",
            "%flectonegrowth_growth_percentage%",
            "%flectonegrowth_growth_max_reached%",
            "%flectonegrowth_growth_active%",
            "%flectonegrowth_has_custom_scale%"
    );

    private static final String TARGET_PREFIX = "target_";
    /** Localized placeholders that accept an explicit {@code _<locale>} or {@code _server} suffix (e.g. {@code gender_ru}). */
    private static final List<String> LOCALIZABLE_KEYS = List.of(
            "gender",
            "height_full",
            "growth_remaining_formatted"
    );

    private static final Set<String> PLACEHOLDER_KEYS = PLACEHOLDERS.stream()
            .map(p -> p.substring("%flectonegrowth_".length(), p.length() - 1))
            .collect(Collectors.toUnmodifiableSet());

    /**
     * PAPI's placeholder API has no async contract - {@link #onRequest} must
     * return a value immediately, and is often called on the main thread. So
     * {@link #resolveOffline} never touches storage itself: a fresh cache hit
     * is served as-is, a stale one is served as-is too (last-known value)
     * while one deduplicated async refresh runs, and a cold miss returns an
     * empty string while the first load runs - the next request (PAPI
     * consumers re-resolve every refresh) then gets real data.
     */
    private static final long OFFLINE_CACHE_TTL_MILLIS = 3_000L;
    /** Backoff window after an offline storage lookup fails so DB outages don't spam queries. */
    private static final long OFFLINE_ERROR_BACKOFF_MILLIS = 10_000L;
    /** A stale entry is only kept (and served while refreshing) this long; beyond it, it is evicted by the sweep. */
    private static final long OFFLINE_CACHE_MAX_AGE_MILLIS = 10 * 60_000L;
    private static final int OFFLINE_CACHE_MAX_ENTRIES = 2_048;
    private static final long OFFLINE_CACHE_SWEEP_EVERY = 200L;
    private static final Logger LOGGER = Logger.getLogger("FlectoneGrowth");

    private final FlectoneGrowthCore core;
    private final Scheduler scheduler;
    private final File statsDir;
    private final Map<UUID, CachedOfflineProfile> offlineCache = new ConcurrentHashMap<>();
    private final Set<UUID> offlineLoadsInFlight = ConcurrentHashMap.newKeySet();
    private final Map<UUID, Long> offlineErrorBackoffUntil = new ConcurrentHashMap<>();
    private final AtomicLong offlineCacheWritesSinceSweep = new AtomicLong();
    private final AtomicLong cacheGeneration = new AtomicLong();

    public PlaceholderAPIHook(FlectoneGrowthCore core, Scheduler scheduler) {
        this(core, scheduler, MigrateCommand.primaryStatsDir());
    }

    PlaceholderAPIHook(FlectoneGrowthCore core, Scheduler scheduler, File statsDir) {
        this.core = core;
        this.scheduler = scheduler;
        this.statsDir = statsDir;
    }

    private record CachedOfflineProfile(OfflineProfile profile, long fetchedAtMillis) {}

    @Override public @NotNull String getIdentifier() { return "flectonegrowth"; }
    @Override public @NotNull String getName() { return "FlectoneGrowth"; }
    @Override public @NotNull String getAuthor() { return "MISQZY"; }
    @Override public @NotNull String getVersion() { return BuildVersion.VERSION; }
    @Override public boolean persist() { return true; }
    @Override public @NotNull List<String> getPlaceholders() { return PLACEHOLDERS; }

    private record ParsedPlaceholder(String key, String explicitLocale, boolean hasExplicitLocale) {}

    /**
     * Parses a placeholder identifier, accepting exact keys in {@link #PLACEHOLDER_KEYS}
     * as well as explicit locale suffixes on {@link #LOCALIZABLE_KEYS} (e.g. {@code gender_ru},
     * {@code height_full_en}, {@code growth_remaining_formatted_server}).
     */
    private ParsedPlaceholder parsePlaceholder(String rawKey) {
        if (PLACEHOLDER_KEYS.contains(rawKey)) {
            return new ParsedPlaceholder(rawKey, null, false);
        }
        for (String base : LOCALIZABLE_KEYS) {
            String prefix = base + "_";
            if (!rawKey.startsWith(prefix)) continue;
            String suffix = rawKey.substring(prefix.length());
            if (suffix.isEmpty()) return null;
            if ("server".equals(suffix)) {
                return new ParsedPlaceholder(base, null, true);
            }
            String resolved = core.messages().resolveLocale(suffix);
            if (resolved != null) {
                return new ParsedPlaceholder(base, resolved, true);
            }
            return null;
        }
        return null;
    }

    @Override
    public String onRequest(@Nullable OfflinePlayer offlinePlayer, @NotNull String params) {
        if (params == null) return null;
        ParsedPlaceholder parsed = parsePlaceholder(params.toLowerCase(Locale.ROOT));
        if (parsed == null) return null;

        GrowthEngine engine = core.growthEngine();
        if (offlinePlayer == null) {
            return switch (parsed.key()) {
                case "height_min" -> ScaleMath.formatValue(engine.minScale());
                case "scale_min" -> ScaleMath.formatRaw(engine.minScale());
                default -> "";
            };
        }

        UUID uuid = offlinePlayer.getUniqueId();
        String locale;
        if (parsed.hasExplicitLocale()) {
            locale = parsed.explicitLocale(); // null for "_server" -> server's configured default locale
        } else {
            locale = engine.isLoaded(uuid)
                    ? core.messages().resolveLocale(engine.clientLocaleOf(uuid))
                    : null;
        }
        return resolveForSubject(engine, offlinePlayer, parsed.key(), locale);
    }

    /**
     * Relational placeholder resolution ({@code %rel_flectonegrowth_<key>%}),
     * rendering the subject's growth data localized to the <em>viewer's</em>
     * client language:
     * <ul>
     *   <li>{@code %rel_flectonegrowth_<key>%} — standard PlaceholderAPI &amp;
     *       FlectonePulse order ({@code one} = subject/owner, {@code two} = viewer).</li>
     *   <li>{@code %rel_flectonegrowth_target_<key>%} — inverted order for plugins
     *       such as NEZNAMY/TAB ({@code one} = viewer, {@code two} = target/owner).</li>
     * </ul>
     */
    @Override
    public String onPlaceholderRequest(@Nullable Player one, @Nullable Player two, @NotNull String identifier) {
        if (identifier == null) return null;
        String raw = identifier.toLowerCase(Locale.ROOT);
        Player subject;
        Player viewer;
        String key;
        if (raw.startsWith(TARGET_PREFIX)) {
            viewer = one;
            subject = two;
            key = raw.substring(TARGET_PREFIX.length());
        } else {
            subject = one;
            viewer = two;
            key = raw;
        }
        if (!PLACEHOLDER_KEYS.contains(key)) return null;

        GrowthEngine engine = core.growthEngine();
        if (subject == null) {
            return switch (key) {
                case "height_min" -> ScaleMath.formatValue(engine.minScale());
                case "scale_min" -> ScaleMath.formatRaw(engine.minScale());
                default -> "";
            };
        }

        Player effectiveViewer = viewer != null ? viewer : subject;
        String viewerLocale = core.messages().resolveLocale(engine.clientLocaleOf(effectiveViewer.getUniqueId()));
        return resolveForSubject(engine, subject, key, viewerLocale);
    }

    private String resolveForSubject(GrowthEngine engine, OfflinePlayer subject, String key, String locale) {
        UUID uuid = subject.getUniqueId();
        // Check in-memory online snapshot first so even a CraftOfflinePlayer handle for a
        // currently-online player gets instant, thread-safe live data (and never touches
        // Bukkit Player methods off-thread).
        OfflineProfile snapshot = engine.snapshotOnline(uuid);
        if (snapshot != null) {
            return resolveProfile(engine, snapshot, key, locale);
        }
        return resolveOffline(engine, subject, key, locale);
    }

    public void clearCache() {
        cacheGeneration.incrementAndGet();
        offlineCache.clear();
        offlineErrorBackoffUntil.clear();
    }

    public void shutdown() {
        clearCache();
        offlineLoadsInFlight.clear();
    }

    private String resolveProfile(GrowthEngine engine, OfflineProfile profile, String key, String locale) {
        return resolve(key, new GrowthData(
                () -> engine.effectiveScale(profile),
                engine::minScale,
                () -> engine.maxScaleFor(profile.gender()),
                () -> core.genderDisplayName(profile.gender(), locale),
                () -> profile.gender().key(),
                () -> engine.secondsUntilFullGrowth(profile),
                () -> engine.growthProgress(profile),
                () -> engine.isAtMaxGrowth(profile),
                profile::hasCustomScale
        ), locale);
    }

    /**
     * Same placeholders, computed from a one-shot {@link OfflineProfile}
     * read straight out of storage instead of the online-only
     * {@code ProfileCache}/live entity attribute - see
     * {@link GrowthEngine#loadOffline} for the (deliberately blocking)
     * tradeoff. Lets leaderboard/hologram plugins showing offline players
     * get real data instead of PAPI's usual empty-string default.
     */
    private String resolveOffline(GrowthEngine engine, OfflinePlayer offlinePlayer, String key, String locale) {
        OfflineProfile profile = cachedOfflineProfile(engine, offlinePlayer.getUniqueId());
        if (profile == null) return ""; // first load still running - see the field javadoc above
        return resolveProfile(engine, profile, key, locale);
    }

    /** Pure cache read; schedules at most one async refresh per uuid when missing or stale. {@code null} on a cold miss or expired entry. */
    private OfflineProfile cachedOfflineProfile(GrowthEngine engine, UUID uuid) {
        long now = System.currentTimeMillis();
        CachedOfflineProfile cached = offlineCache.get(uuid);
        if (cached != null) {
            long age = now - cached.fetchedAtMillis();
            if (age < OFFLINE_CACHE_TTL_MILLIS) {
                return cached.profile();
            }
            if (age >= OFFLINE_CACHE_MAX_AGE_MILLIS) {
                offlineCache.remove(uuid, cached);
                cached = null;
            }
        }
        refreshOfflineAsync(engine, uuid);
        return cached != null ? cached.profile() : null;
    }

    private void refreshOfflineAsync(GrowthEngine engine, UUID uuid) {
        long nowCheck = System.currentTimeMillis();
        Long backoffUntil = offlineErrorBackoffUntil.get(uuid);
        if (backoffUntil != null && nowCheck < backoffUntil) return;

        if (!offlineLoadsInFlight.add(uuid)) return;
        long generation = cacheGeneration.get();
        try {
            scheduler.runAsync(() -> {
                try {
                    OfflineProfile profile = engine.loadOffline(uuid);
                    if (!core.config().networkSyncEnabled() && profile.playedSeconds() == 0L) {
                        long vanillaSeconds = MigrateCommand.readOfflinePlaytimeSeconds(statsDir, uuid);
                        if (vanillaSeconds > 0L) {
                            profile = new OfflineProfile(profile.gender(), profile.customScale(),
                                    profile.targetGrowthSeconds(), vanillaSeconds);
                        }
                    }
                    long now = System.currentTimeMillis();
                    offlineErrorBackoffUntil.remove(uuid);
                    if (cacheGeneration.get() == generation) {
                        offlineCache.put(uuid, new CachedOfflineProfile(profile, now));
                        sweepIfDue(now);
                    }
                } catch (RuntimeException e) {
                    offlineErrorBackoffUntil.put(uuid, System.currentTimeMillis() + OFFLINE_ERROR_BACKOFF_MILLIS);
                    PluginLog.warn(LOGGER, "PlaceholderAPI offline lookup", e);
                } finally {
                    offlineLoadsInFlight.remove(uuid);
                }
            });
        } catch (RuntimeException e) { // e.g. plugin disabled mid-call
            offlineLoadsInFlight.remove(uuid);
        }
    }

    /** Every {@link #OFFLINE_CACHE_SWEEP_EVERY} writes (or whenever over the size cap), evicts entries too old to be worth serving; a still-oversized cache is cleared outright (it is only a cache). */
    private void sweepIfDue(long now) {
        if (offlineCacheWritesSinceSweep.incrementAndGet() < OFFLINE_CACHE_SWEEP_EVERY
                && offlineCache.size() <= OFFLINE_CACHE_MAX_ENTRIES) return;
        offlineCacheWritesSinceSweep.set(0L);
        offlineCache.entrySet().removeIf(e -> now - e.getValue().fetchedAtMillis() >= OFFLINE_CACHE_MAX_AGE_MILLIS);
        if (offlineCache.size() > OFFLINE_CACHE_MAX_ENTRIES) offlineCache.clear();
    }

    /**
     * The one placeholder-key-to-value mapping both {@link #resolveOnline}
     * and {@link #resolveOffline} drive - previously typed out as two
     * identical 14-case switches (one per data source), which meant a new
     * placeholder had to be remembered in both places. Each {@link GrowthData}
     * field stays lazy (a supplier, not a precomputed value) so a request for
     * a single placeholder (PAPI's normal usage - one {@code onRequest} call
     * per placeholder) still only evaluates the one figure it actually needs.
     */
    private String resolve(String params, GrowthData data, String locale) {
        return switch (params.toLowerCase(Locale.ROOT)) {
            case "height" -> ScaleMath.formatValue(data.current().getAsDouble());
            case "height_full" -> ScaleMath.format(data.current().getAsDouble(), core.messages().heightUnit(locale));
            case "height_min" -> ScaleMath.formatValue(data.min().getAsDouble());
            case "height_max" -> ScaleMath.formatValue(data.max().getAsDouble());
            case "scale" -> ScaleMath.formatRaw(data.current().getAsDouble());
            case "scale_min" -> ScaleMath.formatRaw(data.min().getAsDouble());
            case "scale_max" -> ScaleMath.formatRaw(data.max().getAsDouble());
            case "gender" -> data.genderDisplayName().get();
            case "gender_key" -> data.genderKey().get();
            case "growth_remaining_seconds" -> String.valueOf(data.secondsRemaining().getAsLong());
            case "growth_remaining_formatted" -> TimeFormatter.format(data.secondsRemaining().getAsLong(), core.messages(), locale);
            case "growth_percentage" -> ScaleMath.formatPercentage(data.progress().getAsDouble());
            case "growth_max_reached" -> String.valueOf(data.atMax().getAsBoolean());
            case "growth_active" -> String.valueOf(!data.atMax().getAsBoolean() && !data.hasCustomScale().getAsBoolean());
            case "has_custom_scale" -> String.valueOf(data.hasCustomScale().getAsBoolean());
            default -> null;
        };
    }

    /** Lazily-evaluated view over either a live {@link BukkitPlayerAdapter} or a one-shot {@link OfflineProfile} - see {@link #resolve}. */
    private record GrowthData(
            DoubleSupplier current,
            DoubleSupplier min,
            DoubleSupplier max,
            Supplier<String> genderDisplayName,
            Supplier<String> genderKey,
            LongSupplier secondsRemaining,
            DoubleSupplier progress,
            BooleanSupplier atMax,
            BooleanSupplier hasCustomScale
    ) {}
}
