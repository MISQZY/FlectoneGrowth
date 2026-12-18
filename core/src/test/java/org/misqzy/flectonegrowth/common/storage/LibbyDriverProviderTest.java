package org.misqzy.flectonegrowth.common.storage;

import com.alessiodp.libby.Library;
import com.alessiodp.libby.classloader.IsolatedClassLoader;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.File;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverPropertyInfo;
import java.sql.SQLException;
import java.util.Properties;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Logger;

import static org.junit.jupiter.api.Assertions.*;

class LibbyDriverProviderTest {

    private static final Logger LOG = Logger.getLogger("libby-driver-test");

    @TempDir Path tmp;

    private static Path locateTestH2Jar() throws ClassNotFoundException, URISyntaxException {
        Class<?> h2Driver = Class.forName("org.h2.Driver");
        Path jar = Path.of(h2Driver.getProtectionDomain().getCodeSource().getLocation().toURI());
        assertTrue(Files.isRegularFile(jar), "Expected test classpath H2 jar file, got: " + jar);
        return jar;
    }

    @Test
    void downloadsLoadsIsolatedH2DriverAndWorksEndToEndWithH2Storage() throws Exception {
        Path h2Jar = locateTestH2Jar();
        byte[] h2Bytes = Files.readAllBytes(h2Jar);
        String expectedPath = "/" + LibbyDriverProvider.buildLibrary(StorageType.H2).getPath();

        AtomicInteger downloads = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (expectedPath.equals(exchange.getRequestURI().getPath())) {
                downloads.incrementAndGet();
                exchange.sendResponseHeaders(200, h2Bytes.length);
                exchange.getResponseBody().write(h2Bytes);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();

        Path dataDir = tmp.resolve("plugin-data");
        Files.createDirectories(dataDir);
        String repoUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";

        try (LibbyDriverProvider provider = new LibbyDriverProvider(dataDir, LibbyDriverProvider.DEFAULT_LIBS_DIR, LOG, repoUrl)) {
            Driver driver = provider.load(StorageType.H2);
            assertNotNull(driver);
            assertEquals("org.h2.Driver", driver.getClass().getName());
            assertInstanceOf(IsolatedClassLoader.class, driver.getClass().getClassLoader());
            assertNotSame(Class.forName("org.h2.Driver").getClassLoader(), driver.getClass().getClassLoader());
            assertEquals(1, downloads.get());

            // Subsequent load hits the in-memory cache without re-downloading.
            assertSame(driver, provider.load(StorageType.H2));
            assertEquals(1, downloads.get());

            // Real H2Storage opens HikariCP via DriverBackedDataSource using the isolated driver.
            H2Storage storage = new H2Storage(LOG, dataDir.toFile(), "0.6.1", "flectonegrowth", provider);
            try {
                assertTrue(storage.initialize());
                UUID uuid = UUID.randomUUID();
                assertTrue(storage.upsertUsername(uuid, "Alex"));
                assertTrue(storage.setCustomScale(uuid, 1.25));
                assertEquals(uuid, storage.findUuidByUsername("alex"));
                assertEquals(1.25, storage.getCustomScale(uuid));
            } finally {
                storage.close();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void usesPreCachedJarOfflineWithoutNetworkAccess() throws Exception {
        Path h2Jar = locateTestH2Jar();
        Path dataDir = tmp.resolve("offline-data");
        Library lib = LibbyDriverProvider.buildLibrary(StorageType.H2);
        Path cachedJar = dataDir.resolve(LibbyDriverProvider.DEFAULT_LIBS_DIR).resolve(lib.getPath());
        Files.createDirectories(cachedJar.getParent());
        Files.copy(h2Jar, cachedJar);

        // Unreachable repository URL proves no HTTP request is needed when the JAR is already cached.
        try (LibbyDriverProvider provider = new LibbyDriverProvider(dataDir, LibbyDriverProvider.DEFAULT_LIBS_DIR, LOG, "http://127.0.0.1:1/")) {
            Driver driver = provider.load(StorageType.H2);
            assertEquals("org.h2.Driver", driver.getClass().getName());
            assertInstanceOf(IsolatedClassLoader.class, driver.getClass().getClassLoader());
        }
    }

    @Test
    void closedProviderRejectsSubsequentLoadsAndYamlIsRejected() {
        LibbyDriverProvider provider = new LibbyDriverProvider(tmp.resolve("closed"), LibbyDriverProvider.DEFAULT_LIBS_DIR, LOG, "http://127.0.0.1:1/");
        assertThrows(IllegalArgumentException.class, () -> provider.load(StorageType.YAML));
        provider.close();
        assertThrows(IllegalStateException.class, () -> provider.load(StorageType.H2));
    }

    @Test
    void buildsExpectedIsolatedLibrariesFromDriverVersions() {
        Library h2 = LibbyDriverProvider.buildLibrary(StorageType.H2);
        assertEquals("com.h2database", h2.getGroupId());
        assertEquals("h2", h2.getArtifactId());
        assertEquals(DriverVersions.H2, h2.getVersion());
        assertTrue(h2.hasChecksum());
        assertTrue(h2.isIsolatedLoad());
        assertEquals("jdbc-h2", h2.getLoaderId());

        Library mysql = LibbyDriverProvider.buildLibrary(StorageType.MYSQL);
        assertEquals("com.mysql", mysql.getGroupId());
        assertEquals("mysql-connector-j", mysql.getArtifactId());
        assertEquals(DriverVersions.MYSQL, mysql.getVersion());
        assertTrue(mysql.hasChecksum());
        assertTrue(mysql.isIsolatedLoad());
        assertEquals("jdbc-mysql", mysql.getLoaderId());

        Library mariadb = LibbyDriverProvider.buildLibrary(StorageType.MARIADB);
        assertEquals("org.mariadb.jdbc", mariadb.getGroupId());
        assertEquals("mariadb-java-client", mariadb.getArtifactId());
        assertEquals(DriverVersions.MARIADB, mariadb.getVersion());
        assertTrue(mariadb.hasChecksum());
        assertTrue(mariadb.isIsolatedLoad());
        assertEquals("jdbc-mariadb", mariadb.getLoaderId());
    }

    @Test
    void rejectsTamperedDriverDownloadWithInvalidSha256() throws Exception {
        byte[] tampered = "not-a-valid-h2-jar".getBytes();
        String expectedPath = "/" + LibbyDriverProvider.buildLibrary(StorageType.H2).getPath();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            if (expectedPath.equals(exchange.getRequestURI().getPath())) {
                exchange.sendResponseHeaders(200, tampered.length);
                exchange.getResponseBody().write(tampered);
            } else {
                exchange.sendResponseHeaders(404, -1);
            }
            exchange.close();
        });
        server.start();

        Path dataDir = tmp.resolve("tampered-data");
        Files.createDirectories(dataDir);
        String repoUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/";

        try (LibbyDriverProvider provider = new LibbyDriverProvider(dataDir, LibbyDriverProvider.DEFAULT_LIBS_DIR, LOG, repoUrl)) {
            assertThrows(RuntimeException.class, () -> provider.load(StorageType.H2));
            Path target = dataDir.resolve(LibbyDriverProvider.DEFAULT_LIBS_DIR).resolve(LibbyDriverProvider.buildLibrary(StorageType.H2).getPath());
            assertFalse(Files.exists(target), "Tampered file must never be persisted to libs cache");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void driverBackedDataSourceThrowsWhenDriverDeclinesUrlAndCopiesCredentials() throws Exception {
        AtomicReference<Properties> seen = new AtomicReference<>();
        Driver nullDriver = new StubDriver() {
            @Override
            public Connection connect(String url, Properties info) {
                seen.set(info);
                return null;
            }
        };

        Properties base = new Properties();
        base.setProperty("cachePrepStmts", "true");
        DriverBackedDataSource ds = new DriverBackedDataSource(nullDriver, "jdbc:example://localhost/db", base);

        assertThrows(SQLException.class, () -> ds.getConnection("alice", "secret"));
        assertEquals("alice", seen.get().getProperty("user"));
        assertEquals("secret", seen.get().getProperty("password"));
        assertEquals("true", seen.get().getProperty("cachePrepStmts"));
        assertNull(base.getProperty("user"), "Base properties must not be mutated");

        // Verify File-backed H2 works through DriverBackedDataSource with CLASSPATH provider too.
        File dbDir = tmp.resolve("ds-h2").toFile();
        assertTrue(dbDir.mkdirs());
        Driver h2 = JdbcDriverProvider.CLASSPATH.load(StorageType.H2);
        DriverBackedDataSource h2Ds = new DriverBackedDataSource(
                h2, "jdbc:h2:file:" + new File(dbDir, "test").getAbsolutePath() + ";DB_CLOSE_ON_EXIT=FALSE", new Properties());
        try (Connection c = h2Ds.getConnection()) {
            assertTrue(c.isValid(5));
        }
    }

    private abstract static class StubDriver implements Driver {
        @Override public boolean acceptsURL(String url) { return false; }
        @Override public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) { return new DriverPropertyInfo[0]; }
        @Override public int getMajorVersion() { return 1; }
        @Override public int getMinorVersion() { return 0; }
        @Override public boolean jdbcCompliant() { return false; }
        @Override public Logger getParentLogger() { return LOG; }
    }
}
