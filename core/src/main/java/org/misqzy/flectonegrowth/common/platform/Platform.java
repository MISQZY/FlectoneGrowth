package org.misqzy.flectonegrowth.common.platform;

import org.misqzy.flectonegrowth.common.storage.JdbcDriverProvider;

import java.io.File;
import java.util.logging.Logger;

/** Handle to whatever platform (Bukkit-API server, proxy, ...) hosts this module. */
public interface Platform {

    String name();

    /** Unique identifier for this server within a network - used to tag/skip sync messages. */
    String serverId();

    File dataFolder();

    Logger logger();

    Scheduler scheduler();

    /** Supplies SQL JDBC drivers (e.g. lazily downloaded via Libby); defaults to classpath lookup for tests. */
    default JdbcDriverProvider driverProvider() {
        return JdbcDriverProvider.CLASSPATH;
    }
}
