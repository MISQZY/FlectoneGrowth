package org.misqzy.flectonegrowth.common.log;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Console-friendly failure logging: one concise line per failure ("operation failed: RootCause: message"),
 * with the full stack trace only at {@link Level#FINE}. Identical failures (same level, operation, and root
 * cause) are rate-limited to one line per minute and report how many were suppressed, so a database outage
 * produces a single recurring line instead of one multi-screen trace per player.
 */
public final class PluginLog {

    static final long WINDOW_NANOS = TimeUnit.SECONDS.toNanos(60);
    private static final int MAX_TRACKED = 256;
    private static final int MAX_MESSAGE = 200;
    private static final String OVERFLOW_KEY = "<overflow>";

    private static final class State {
        long lastLoggedNanos;
        boolean hasLogged;
        int suppressed;
    }

    private static final Map<String, State> STATES = new ConcurrentHashMap<>();
    private static volatile LongSupplier clockNanos = System::nanoTime;

    private PluginLog() {}

    /** Test hook: overrides the monotonic nanosecond clock without reflection. */
    static void setClockForTest(LongSupplier clock) {
        clockNanos = clock != null ? clock : System::nanoTime;
    }

    /** Test hook: clears rate-limit state and restores {@link System#nanoTime()}. */
    static void resetForTest() {
        STATES.clear();
        clockNanos = System::nanoTime;
    }

    /** Logs {@code operation + " failed: " + cause} at SEVERE (rate-limited). */
    public static void error(Logger logger, String operation, Throwable t) {
        log(logger, Level.SEVERE, operation, t);
    }

    /** Logs {@code operation + " failed: " + cause} at WARNING (rate-limited). */
    public static void warn(Logger logger, String operation, Throwable t) {
        log(logger, Level.WARNING, operation, t);
    }

    /** One-line description of the root cause: {@code SimpleName: first line of message}. */
    public static String describe(Throwable t) {
        if (t == null) return "UnknownError";
        Throwable root = t;
        for (int i = 0; i < 16 && root.getCause() != null && root.getCause() != root; i++) root = root.getCause();
        String msg = root.getMessage();
        String head = root.getClass().getSimpleName();
        if (head.isEmpty()) head = root.getClass().getName();
        if (msg != null && !msg.isBlank()) {
            String line = sanitizeSingleLine(msg);
            if (!line.isEmpty()) {
                if (line.length() > MAX_MESSAGE) line = line.substring(0, MAX_MESSAGE) + "...";
                head += ": " + line;
            }
        }
        // Programming errors (not I/O or SQL failures) are useless without a location.
        if (!(root instanceof java.sql.SQLException) && !(root instanceof java.io.IOException)) {
            StackTraceElement[] trace = root.getStackTrace();
            if (trace.length > 0) head += " (at " + trace[0] + ")";
        }
        return head;
    }

    private static String sanitizeSingleLine(String msg) {
        String stripped = msg.strip();
        int end = stripped.length();
        for (int i = 0; i < end; i++) {
            char c = stripped.charAt(i);
            if (c == '\n' || c == '\r') {
                end = i;
                break;
            }
        }
        StringBuilder sb = new StringBuilder(end);
        for (int i = 0; i < end; i++) {
            char c = stripped.charAt(i);
            if (c == '\t') sb.append(' ');
            else if (c >= 0x20 && c != 0x7F) sb.append(c);
        }
        return sb.toString().strip();
    }

    private static void log(Logger logger, Level level, String operation, Throwable t) {
        String cause = describe(t);
        String key = level.getName() + '|' + operation + '|' + cause;
        long now = clockNanos.getAsLong();

        if (!STATES.containsKey(key) && STATES.size() >= MAX_TRACKED) {
            pruneExpired(now);
            if (STATES.size() >= MAX_TRACKED) {
                key = level.getName() + '|' + OVERFLOW_KEY;
            }
        }

        final int[] repeated = {0};
        final boolean[] emit = {false};
        STATES.compute(key, (k, existing) -> {
            State s = existing != null ? existing : new State();
            if (s.hasLogged && (now - s.lastLoggedNanos) < WINDOW_NANOS) {
                if (s.suppressed < Integer.MAX_VALUE) s.suppressed++;
                emit[0] = false;
            } else {
                repeated[0] = s.suppressed;
                s.suppressed = 0;
                s.lastLoggedNanos = now;
                s.hasLogged = true;
                emit[0] = true;
            }
            return s;
        });

        if (logger.isLoggable(Level.FINE)) logger.log(Level.FINE, operation + " failed", t);
        if (!emit[0]) return;
        String suffix = repeated[0] > 0 ? " (repeated " + repeated[0] + " times)" : "";
        logger.log(level, operation + " failed: " + cause + suffix);
    }

    private static void pruneExpired(long now) {
        for (String key : STATES.keySet()) {
            STATES.computeIfPresent(key, (k, s) -> (s.hasLogged && (now - s.lastLoggedNanos) >= WINDOW_NANOS) ? null : s);
        }
    }
}
