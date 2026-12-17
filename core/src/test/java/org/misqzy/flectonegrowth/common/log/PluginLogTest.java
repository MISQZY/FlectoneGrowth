package org.misqzy.flectonegrowth.common.log;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class PluginLogTest {

    private static final class Capture extends Handler {
        final List<LogRecord> records = new ArrayList<>();
        @Override public void publish(LogRecord r) { records.add(r); }
        @Override public void flush() {}
        @Override public void close() {}
    }

    @AfterEach
    void tearDown() {
        PluginLog.resetForTest();
    }

    private static Logger logger(Capture cap) {
        Logger l = Logger.getLogger("pluginlog-test-" + UUID.randomUUID());
        l.setUseParentHandlers(false);
        l.setLevel(Level.INFO);
        l.addHandler(cap);
        return l;
    }

    @Test
    void identicalFailuresWithinWindowAreSuppressedThenReported() {
        AtomicLong now = new AtomicLong(TimeUnit.SECONDS.toNanos(100));
        PluginLog.setClockForTest(now::get);

        Capture cap = new Capture();
        Logger log = logger(cap);
        String op = "load-" + UUID.randomUUID();
        Throwable t = new java.sql.SQLException("connection refused");

        PluginLog.error(log, op, t);
        PluginLog.error(log, op, t);
        PluginLog.error(log, op, t);
        assertEquals(1, cap.records.size());
        assertEquals(Level.SEVERE, cap.records.get(0).getLevel());
        assertEquals(op + " failed: SQLException: connection refused", cap.records.get(0).getMessage());

        now.addAndGet(TimeUnit.SECONDS.toNanos(61));
        PluginLog.error(log, op, t);
        assertEquals(2, cap.records.size());
        assertEquals(op + " failed: SQLException: connection refused (repeated 2 times)", cap.records.get(1).getMessage());

        // counter was reset: next window starts clean
        now.addAndGet(TimeUnit.SECONDS.toNanos(61));
        PluginLog.error(log, op, t);
        assertEquals(op + " failed: SQLException: connection refused", cap.records.get(2).getMessage());
    }

    @Test
    void differentOperationCauseOrLevelIsLoggedIndependently() {
        Capture cap = new Capture();
        Logger log = logger(cap);
        String op = "save-" + UUID.randomUUID();
        Throwable io = new java.io.IOException("disk full");
        PluginLog.warn(log, op, io);
        PluginLog.error(log, op, io); // different level must not be suppressed by preceding warn
        PluginLog.warn(log, op, new java.io.IOException("other"));
        PluginLog.warn(log, op + "-2", io);
        assertEquals(4, cap.records.size());
        assertEquals(Level.WARNING, cap.records.get(0).getLevel());
        assertEquals(Level.SEVERE, cap.records.get(1).getLevel());
    }

    @Test
    void describeUsesRootCauseFirstLineAndTruncates() {
        Throwable t = new RuntimeException("wrapper", new java.sql.SQLException("first line\nsecond line"));
        assertEquals("SQLException: first line", PluginLog.describe(t));
        String longMsg = "x".repeat(500);
        String d = PluginLog.describe(new java.io.IOException(longMsg));
        assertEquals("IOException: " + "x".repeat(200) + "...", d);
        assertEquals("SQLException", PluginLog.describe(new java.sql.SQLException()));
    }

    @Test
    void programmingErrorsGetALocation() {
        String d = PluginLog.describe(new IllegalStateException("boom"));
        assertTrue(d.startsWith("IllegalStateException: boom (at "), d);
    }
}
