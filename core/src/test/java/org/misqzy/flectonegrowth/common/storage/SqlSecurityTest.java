package org.misqzy.flectonegrowth.common.storage;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class SqlSecurityTest {

    private static SqlConnectionSettings settings(String host, int port, String db, String params) {
        return new SqlConnectionSettings(host, port, db, "user", "pass", "flectonegrowth", params, 10, 2, 30_000L, 600_000L, 1_800_000L);
    }

    @Test
    void tableNamesAllowlistRejectsInjection() {
        TableNames valid = new TableNames("my_server_1");
        assertEquals("my_server_1_player", valid.player());
        assertThrows(IllegalArgumentException.class, () -> new TableNames("bad; DROP TABLE x--"));
        assertThrows(IllegalArgumentException.class, () -> new TableNames("123_starts_with_digit"));
        assertThrows(IllegalArgumentException.class, () -> new TableNames("a".repeat(33)));
    }

    @Test
    void jdbcUrlRejectsEncodedParamsMariaDbInfileAndAddressEqualsHost() {
        String ok = AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("db.example.com", 3306, "growth", "sslMode=REQUIRED&characterEncoding=utf8"), "sslMode=PREFERRED");
        assertEquals("jdbc:mysql://db.example.com:3306/growth?sslMode=REQUIRED&characterEncoding=utf8", ok);

        // IPv6 host allowed
        String ipv6 = AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mariadb://", settings("[::1]", 3306, "growth", ""), "sslMode=trust");
        assertEquals("jdbc:mariadb://[::1]:3306/growth?sslMode=trust", ipv6);

        // Percent-encoded autoDeserialize bypass blocked
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("localhost", 3306, "growth", "%61utoDeserialize=true"), "sslMode=PREFERRED"));
        // MariaDB allowLocalInfile blocked
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mariadb://", settings("localhost", 3306, "growth", "allowLocalInfile=true"), "sslMode=trust"));
        // Dangerous socketFactory / sessionVariables blocked
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("localhost", 3306, "growth", "socketFactory=evil.Factory"), "sslMode=PREFERRED"));
        // MySQL address-equals host injection blocked
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("(host=127.0.0.1,port=3306,allowLoadLocalInfile=true)", 3306, "growth", ""), "sslMode=PREFERRED"));
        // Extended MySQL/MariaDB classloading, keystore/cert-path, and credential override params blocked
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("localhost", 3306, "growth", "propertiesTransform=evil.Transform"), "sslMode=PREFERRED"));
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mariadb://", settings("localhost", 3306, "growth", "serverSslCert=/etc/passwd"), "sslMode=disable"));
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mariadb://", settings("localhost", 3306, "growth", "keyStore=/tmp/x&user=root"), "sslMode=disable"));

        // Unknown / undocumented parameters are also rejected by the strict allowlist
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("localhost", 3306, "growth", "useConfigs=maxPerformance"), "sslMode=PREFERRED"));
        assertThrows(IllegalArgumentException.class, () -> AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mysql://", settings("localhost", 3306, "growth", "customUnknownFlag=1"), "sslMode=PREFERRED"));

        // Safe TLS, timeout, and batching params pass allowlist
        String rich = AbstractSqlStorage.buildSanitizedJdbcUrl(
                "jdbc:mariadb://",
                settings("db.example.com", 3306, "growth",
                        "sslMode=verify-full&timezone=UTC&connectTimeout=5000&socketTimeout=15000&rewriteBatchedStatements=true"),
                "sslMode=disable&timezone=UTC");
        assertTrue(rich.contains("rewriteBatchedStatements=true"));
    }
}
