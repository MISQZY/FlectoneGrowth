package org.misqzy.flectonegrowth.common.update;

import org.misqzy.flectonegrowth.common.config.migration.VersionComparator;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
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
    private static final Pattern SAFE_REPO_SEGMENT = Pattern.compile("^[A-Za-z0-9._-]+$");

    private UpdateChecker() {}

    /**
     * @return the latest stable tag's version (leading {@code v}/{@code V} stripped) if it's
     * newer than {@code currentVersion} (including a matching stable release when running a
     * {@code -SNAPSHOT}/pre-release build), per {@link VersionComparator}; empty if not, or if
     * the check couldn't complete for any reason.
     */
    public static Optional<String> latestVersionIfNewer(String owner, String repo, String currentVersion, Logger logger) {
        if (!isSafeSegment(owner) || !isSafeSegment(repo)) {
            logFine(logger, "Update check: invalid GitHub repository coordinates", null);
            return Optional.empty();
        }
        try (HttpClient client = HttpClient.newBuilder().connectTimeout(TIMEOUT).build()) {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create("https://api.github.com/repos/" + owner + "/" + repo + "/tags?per_page=100"))
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", "FlectoneGrowth/" + (currentVersion != null ? currentVersion : "unknown"))
                    .timeout(TIMEOUT)
                    .GET()
                    .build();

            HttpResponse<Optional<String>> response = client
                    .sendAsync(request, info -> info.statusCode() == 200
                            ? new BoundedUtf8Subscriber(MAX_RESPONSE_BYTES)
                            : HttpResponse.BodySubscribers.replacing(Optional.empty()))
                    .get(TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);

            if (response.statusCode() != 200) {
                if (logger != null) {
                    logger.log(Level.FINE, "Update check: GitHub returned HTTP {0}", response.statusCode());
                }
                return Optional.empty();
            }

            Optional<String> body = response.body();
            if (body == null || body.isEmpty()) {
                logFine(logger, "Update check: response exceeded size limit", null);
                return Optional.empty();
            }
            String latest = highestTag(body.get());
            if (latest != null && isNewerRelease(latest, currentVersion)) {
                return Optional.of(latest);
            }
            return Optional.empty();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            logFine(logger, "Update check interrupted", e);
            return Optional.empty();
        } catch (Exception e) {
            logFine(logger, "Update check failed", e);
            return Optional.empty();
        }
    }

    static boolean isNewerRelease(String candidateStable, String currentVersion) {
        if (candidateStable == null || candidateStable.isBlank()) return false;
        int cmp = VersionComparator.compare(candidateStable, currentVersion);
        if (cmp > 0) return true;
        return cmp == 0 && currentVersion != null && currentVersion.indexOf('-') >= 0;
    }

    private static boolean isSafeSegment(String segment) {
        return segment != null && SAFE_REPO_SEGMENT.matcher(segment).matches()
                && !".".equals(segment) && !"..".equals(segment);
    }

    private static void logFine(Logger logger, String message, Throwable cause) {
        if (logger == null) return;
        if (cause != null) logger.log(Level.FINE, message, cause);
        else logger.log(Level.FINE, message);
    }

    /**
     * Streams response bytes up to {@code maxBytes}, cancelling the HTTP subscription immediately
     * if exceeded - while letting {@code sendAsync(...).get(TIMEOUT)} bound total body transfer time.
     */
    private static final class BoundedUtf8Subscriber implements HttpResponse.BodySubscriber<Optional<String>> {
        private final int maxBytes;
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private final CompletableFuture<Optional<String>> result = new CompletableFuture<>();
        private Flow.Subscription subscription;
        private boolean overflowed;

        BoundedUtf8Subscriber(int maxBytes) {
            this.maxBytes = maxBytes;
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (overflowed) return;
            for (ByteBuffer buf : items) {
                int len = buf.remaining();
                if (out.size() + len > maxBytes) {
                    overflowed = true;
                    if (subscription != null) subscription.cancel();
                    result.complete(Optional.empty());
                    return;
                }
                byte[] chunk = new byte[len];
                buf.get(chunk);
                out.write(chunk, 0, len);
            }
        }

        @Override
        public void onError(Throwable throwable) {
            result.completeExceptionally(throwable);
        }

        @Override
        public void onComplete() {
            if (!overflowed) {
                result.complete(Optional.of(out.toString(StandardCharsets.UTF_8)));
            }
        }

        @Override
        public CompletionStage<Optional<String>> getBody() {
            return result;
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
