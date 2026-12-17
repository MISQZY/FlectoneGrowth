package org.misqzy.flectonegrowth.common.update;

import org.misqzy.flectonegrowth.common.config.migration.VersionComparator;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Checks a GitHub repository's tags for a stable release version newer than
 * the one currently running, with zero Bukkit dependency so any platform module
 * can reuse it.
 */
public final class UpdateChecker {

    private static final Duration TIMEOUT = Duration.ofSeconds(10);
    private static final int MAX_RESPONSE_BYTES = 1_048_576; // 1 MiB safety cap
    /** Matches stable numeric release tags only (e.g. {@code v0.3.0}, {@code 1.2.3.4}); skips pre-releases like {@code -beta.1}. */
    private static final Pattern STABLE_TAG = Pattern.compile("^[vV]?(\\d+(?:\\.\\d+){1,3})$");

    private UpdateChecker() {}

    /**
     * @return the latest stable tag's version (leading {@code v}/{@code V} stripped) if it's
     * newer than {@code currentVersion}, per {@link VersionComparator}; empty if not, or if
     * the check couldn't complete for any reason.
     */
    public static Optional<String> latestVersionIfNewer(String owner, String repo, String currentVersion, Logger logger) {
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.github.com/repos/" + owner + "/" + repo + "/tags?per_page=100"))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "FlectoneGrowth/" + (currentVersion != null ? currentVersion : "unknown"))
                    .timeout(TIMEOUT)
                    .GET()
                    .build();
            HttpResponse<InputStream> response = client.send(request, HttpResponse.BodyHandlers.ofInputStream());
            if (response.statusCode() != 200) {
                try (InputStream ignored = response.body()) {}
                logger.log(Level.FINE, "Update check: GitHub returned HTTP {0}", response.statusCode());
                return Optional.empty();
            }

            String body = readBounded(response.body(), MAX_RESPONSE_BYTES);
            if (body == null) {
                logger.log(Level.FINE, "Update check: response exceeded size limit");
                return Optional.empty();
            }
            String latest = highestTag(body);
            if (latest != null && VersionComparator.compare(latest, currentVersion) > 0) {
                return Optional.of(latest);
            }
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logger.log(Level.FINE, "Update check interrupted", e);
            return Optional.empty();
        } catch (Exception e) {
            logger.log(Level.FINE, "Update check failed", e);
            return Optional.empty();
        }
    }

    private static String readBounded(InputStream in, int maxBytes) throws IOException {
        try (InputStream stream = in; ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            byte[] buf = new byte[4096];
            int total = 0;
            int read;
            while ((read = stream.read(buf)) != -1) {
                total += read;
                if (total > maxBytes) return null;
                out.write(buf, 0, read);
            }
            return out.toString(StandardCharsets.UTF_8);
        }
    }

    static String highestTag(String tagsJson) {
        if (tagsJson == null || tagsJson.isBlank()) return null;
        LoaderOptions opts = new LoaderOptions();
        opts.setCodePointLimit(MAX_RESPONSE_BYTES);
        opts.setMaxAliasesForCollections(10);
        opts.setNestingDepthLimit(16);
        Object parsed = new Yaml(new SafeConstructor(opts)).load(tagsJson);
        if (!(parsed instanceof List<?> tags)) return null;

        String highest = null;
        for (Object entry : tags) {
            if (!(entry instanceof Map<?, ?> tag)) continue;
            Object name = tag.get("name");
            if (!(name instanceof String tagName)) continue;

            Matcher m = STABLE_TAG.matcher(tagName.trim());
            if (!m.matches()) continue;
            String version = m.group(1);
            if (highest == null || VersionComparator.compare(version, highest) > 0) {
                highest = version;
            }
        }
        return highest;
    }
}
