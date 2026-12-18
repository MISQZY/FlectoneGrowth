package org.misqzy.flectonegrowth.common.storage;

import com.alessiodp.libby.Library;
import com.alessiodp.libby.LibraryManager;
import com.alessiodp.libby.classloader.IsolatedClassLoader;
import com.alessiodp.libby.logging.adapters.JDKLogAdapter;
import com.alessiodp.libby.logging.adapters.LogAdapter;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Driver;
import java.util.EnumMap;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.logging.Logger;

/**
 * Lazily downloads and loads SQL JDBC drivers (H2, MySQL, MariaDB) using
 * Flectone's Libby fork ({@code net.flectone:libby-core}).
 *
 * <p>Each driver is verified against its pinned SHA-256 checksum on download
 * and loaded into its own {@link IsolatedClassLoader} instead of the plugin's
 * classpath, which avoids all {@code URLClassLoader} reflection / {@code Unsafe}
 * hacks, requires no runtime bytecode relocation, and guarantees zero conflicts
 * with other plugins' driver versions.</p>
 */
public final class LibbyDriverProvider implements JdbcDriverProvider, AutoCloseable {

    public static final String DEFAULT_LIBS_DIR = "libs";

    private final Path libsDirectory;
    private final Logger logger;
    private final IsolatedLibraryManager libraryManager;
    private final Map<StorageType, Driver> loaded = new EnumMap<>(StorageType.class);
    private final Map<StorageType, String> activeLoaderIds = new EnumMap<>(StorageType.class);
    private final Object loadLock = new Object();
    private boolean closed;

    public LibbyDriverProvider(Path dataDirectory, Logger logger) {
        this(dataDirectory, DEFAULT_LIBS_DIR, logger, null);
    }

    /** Package-private constructor allowing tests to point at a local repository instead of Maven Central. */
    LibbyDriverProvider(Path dataDirectory, String directoryName, Logger logger, String repositoryUrl) {
        Objects.requireNonNull(dataDirectory, "dataDirectory");
        Objects.requireNonNull(directoryName, "directoryName");
        this.logger = Objects.requireNonNull(logger, "logger");
        this.libsDirectory = dataDirectory.resolve(directoryName);
        this.libraryManager = new IsolatedLibraryManager(new JDKLogAdapter(logger), dataDirectory, directoryName);
        if (repositoryUrl != null && !repositoryUrl.isBlank()) {
            this.libraryManager.addRepository(repositoryUrl);
        } else {
            this.libraryManager.addMavenCentral();
        }
    }

    @Override
    public Driver load(StorageType type) throws Exception {
        Objects.requireNonNull(type, "type");
        if (type == StorageType.YAML) {
            throw new IllegalArgumentException("YAML storage does not use a JDBC driver");
        }

        synchronized (loadLock) {
            if (closed) {
                throw new IllegalStateException("LibbyDriverProvider is closed");
            }
            Driver cached = loaded.get(type);
            if (cached != null) return cached;

            Library library = buildLibrary(type);
            Path expectedFile = libsDirectory.resolve(library.getPath());
            boolean alreadyCached = Files.exists(expectedFile);
            if (!alreadyCached) {
                logger.info("Downloading " + type + " JDBC driver (" + library + ")...");
            }

            try {
                libraryManager.loadLibrary(library);
            } catch (RuntimeException e) {
                if (alreadyCached) {
                    logger.severe("Failed to load cached " + type + " JDBC driver from "
                            + expectedFile.toAbsolutePath() + " (file may be corrupted; delete it to re-download).");
                } else {
                    logger.severe("Failed to download " + type + " JDBC driver (" + library
                            + "). If this server has no internet access, place the JAR manually at: "
                            + expectedFile.toAbsolutePath());
                }
                throw e;
            }

            String loaderId = loaderId(type);
            IsolatedClassLoader classLoader = libraryManager.getIsolatedClassLoaderById(loaderId);
            if (classLoader == null) {
                throw new IllegalStateException("Isolated class loader '" + loaderId + "' was not created for " + library);
            }
            activeLoaderIds.put(type, loaderId);

            String driverClassName = JdbcDriverProvider.driverClassName(type);
            Class<?> driverClass = Class.forName(driverClassName, true, classLoader);
            Driver driver = (Driver) driverClass.getDeclaredConstructor().newInstance();
            loaded.put(type, driver);
            return driver;
        }
    }

    @Override
    public void close() {
        synchronized (loadLock) {
            if (closed) return;
            closed = true;
            loaded.clear();
            for (Map.Entry<StorageType, String> entry : activeLoaderIds.entrySet()) {
                IsolatedClassLoader classLoader = libraryManager.getIsolatedClassLoaderById(entry.getValue());
                if (classLoader == null) continue;
                cleanupDriverResources(entry.getKey(), classLoader);
                try {
                    classLoader.close();
                } catch (IOException e) {
                    logger.fine("Failed to close isolated JDBC classloader '" + entry.getValue() + "': " + e.getMessage());
                }
            }
            activeLoaderIds.clear();
        }
    }

    /** Stops driver-owned global hooks/threads (H2 DriverManager entry, MySQL cleanup daemon) before closing the classloader. */
    private void cleanupDriverResources(StorageType type, IsolatedClassLoader classLoader) {
        try {
            switch (type) {
                case H2 -> Class.forName("org.h2.Driver", false, classLoader)
                        .getMethod("unload")
                        .invoke(null);
                case MYSQL -> Class.forName("com.mysql.cj.jdbc.AbandonedConnectionCleanupThread", false, classLoader)
                        .getMethod("checkedShutdown")
                        .invoke(null);
                default -> {}
            }
        } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
            logger.fine("Skipping optional " + type + " driver cleanup: " + e.getMessage());
        }
    }

    static Library buildLibrary(StorageType type) {
        return switch (type) {
            case H2 -> Library.builder()
                    .groupId("com{}h2database")
                    .artifactId("h2")
                    .version(DriverVersions.H2)
                    .checksumFromBase64(DriverVersions.H2_SHA256)
                    .isolatedLoad(true)
                    .loaderId(loaderId(type))
                    .build();
            case MYSQL -> Library.builder()
                    .groupId("com{}mysql")
                    .artifactId("mysql-connector-j")
                    .version(DriverVersions.MYSQL)
                    .checksumFromBase64(DriverVersions.MYSQL_SHA256)
                    .isolatedLoad(true)
                    .loaderId(loaderId(type))
                    .build();
            case MARIADB -> Library.builder()
                    .groupId("org{}mariadb{}jdbc")
                    .artifactId("mariadb-java-client")
                    .version(DriverVersions.MARIADB)
                    .checksumFromBase64(DriverVersions.MARIADB_SHA256)
                    .isolatedLoad(true)
                    .loaderId(loaderId(type))
                    .build();
            case YAML -> throw new IllegalArgumentException("YAML storage does not use a JDBC driver");
        };
    }

    private static String loaderId(StorageType type) {
        return "jdbc-" + type.name().toLowerCase(Locale.ROOT);
    }

    /**
     * Pure-JDK {@link LibraryManager} that only supports {@code isolatedLoad(true)},
     * avoiding platform-specific {@code URLClassLoader} reflective mutation.
     */
    private static final class IsolatedLibraryManager extends LibraryManager {
        IsolatedLibraryManager(LogAdapter logAdapter, Path dataDirectory, String directoryName) {
            super(logAdapter, dataDirectory, directoryName);
        }

        @Override
        protected void addToClasspath(Path file) {
            throw new UnsupportedOperationException("IsolatedLibraryManager only supports isolatedLoad(true)");
        }
    }
}
