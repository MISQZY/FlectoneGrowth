plugins {
    id("java-library")
}

dependencies {
    api("net.kyori:adventure-api:${project.findProperty("adventureVersion")}")
    api("net.kyori:adventure-text-minimessage:${project.findProperty("adventureVersion")}")
    api("org.yaml:snakeyaml:${project.findProperty("snakeyamlVersion")}")

    implementation("com.zaxxer:HikariCP:${project.findProperty("hikariVersion")}")
    // Pure-JDK runtime library downloader (no platform reflection needed because
    // JDBC drivers load via IsolatedClassLoader + DriverBackedDataSource).
    implementation("net.flectone:libby-core:${project.findProperty("libbyVersion")}")

    compileOnly("org.jetbrains:annotations:${project.findProperty("annotationsVersion")}")

    testImplementation(platform("org.junit:junit-bom:${project.findProperty("junitVersion")}"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    // H2 is downloaded lazily at runtime via Libby; storage tests supply it on the test classpath.
    testRuntimeOnly("com.h2database:h2:${project.findProperty("h2Version")}")
}

// Single source of truth for runtime-downloaded JDBC driver versions: read from
// gradle.properties so bumping h2Version/mysqlVersion/mariadbVersion updates both
// tests and Libby's runtime Maven coordinates together.
val driverVersionsDir = layout.buildDirectory.dir("generated/sources/driverVersions/java/main")
val generateDriverVersions = tasks.register("generateDriverVersions") {
    val h2 = providers.gradleProperty("h2Version").get()
    val h2Sha256 = providers.gradleProperty("h2Sha256").get()
    val mysql = providers.gradleProperty("mysqlVersion").get()
    val mysqlSha256 = providers.gradleProperty("mysqlSha256").get()
    val mariadb = providers.gradleProperty("mariadbVersion").get()
    val mariadbSha256 = providers.gradleProperty("mariadbSha256").get()
    inputs.property("h2Version", h2)
    inputs.property("h2Sha256", h2Sha256)
    inputs.property("mysqlVersion", mysql)
    inputs.property("mysqlSha256", mysqlSha256)
    inputs.property("mariadbVersion", mariadb)
    inputs.property("mariadbSha256", mariadbSha256)
    outputs.dir(driverVersionsDir)
    doLast {
        val packageDir = driverVersionsDir.get().dir("org/misqzy/flectonegrowth/common/storage").asFile
        packageDir.mkdirs()
        packageDir.resolve("DriverVersions.java").writeText(
            """
            package org.misqzy.flectonegrowth.common.storage;

            /** Generated from gradle.properties - do not edit by hand. */
            public final class DriverVersions {
                public static final String H2 = "$h2";
                public static final String H2_SHA256 = "$h2Sha256";
                public static final String MYSQL = "$mysql";
                public static final String MYSQL_SHA256 = "$mysqlSha256";
                public static final String MARIADB = "$mariadb";
                public static final String MARIADB_SHA256 = "$mariadbSha256";
                private DriverVersions() {}
            }
            """.trimIndent()
        )
    }
}
sourceSets["main"].java.srcDir(generateDriverVersions)

tasks.test {
    useJUnitPlatform()
    // Message-catalog tests read the bundled localizations straight from the bukkit module.
    val locDir = rootProject.file("minecraft/bukkit/src/main/resources/localizations")
    inputs.dir(locDir).withPathSensitivity(PathSensitivity.RELATIVE)
    systemProperty("localizations.dir", locDir.absolutePath)
}

// Separate Testcontainers integration test suite (real MySQL & MariaDB containers).
// Compiled during normal `build` / `check`, executed explicitly via `:core:integrationTest`
// (and in CI on ubuntu-latest where Docker is available).
val integrationTest = sourceSets.create("integrationTest") {
    compileClasspath += sourceSets["main"].output
    runtimeClasspath += sourceSets["main"].output
}

configurations[integrationTest.implementationConfigurationName].extendsFrom(configurations.implementation.get())
configurations[integrationTest.runtimeOnlyConfigurationName].extendsFrom(configurations.runtimeOnly.get())

dependencies {
    "integrationTestImplementation"(platform("org.junit:junit-bom:${project.findProperty("junitVersion")}"))
    "integrationTestImplementation"("org.junit.jupiter:junit-jupiter")
    "integrationTestRuntimeOnly"("org.junit.platform:junit-platform-launcher")
    "integrationTestImplementation"(platform("org.testcontainers:testcontainers-bom:${project.findProperty("testcontainersVersion")}"))
    "integrationTestImplementation"("org.testcontainers:junit-jupiter")
    "integrationTestImplementation"("org.testcontainers:mysql")
    "integrationTestImplementation"("org.testcontainers:mariadb")
    "integrationTestRuntimeOnly"("com.mysql:mysql-connector-j:${project.findProperty("mysqlVersion")}")
    "integrationTestRuntimeOnly"("org.mariadb.jdbc:mariadb-java-client:${project.findProperty("mariadbVersion")}")
    "integrationTestRuntimeOnly"("com.h2database:h2:${project.findProperty("h2Version")}")
    "integrationTestRuntimeOnly"("org.slf4j:slf4j-simple:${project.findProperty("slf4jVersion")}")
}

val integrationTestTask = tasks.register<Test>("integrationTest") {
    description = "Runs Testcontainers integration tests against real MySQL and MariaDB instances."
    group = LifecycleBasePlugin.VERIFICATION_GROUP
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    useJUnitPlatform()
    shouldRunAfter(tasks.test)
}

tasks.named("check") {
    dependsOn(tasks.named(integrationTest.compileJavaTaskName))
}

// core is a plain library jar consumed by every platform module - it is
// never shaded/published on its own, so no shadow plugin is applied here.
