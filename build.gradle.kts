plugins {
    java
    // com.gradleup.shadow is the actively maintained fork of shadow with
    // Gradle 9 support and current ASM bytecode handling.
    id("com.gradleup.shadow") version "9.6.1" apply false
}

allprojects {
    group = "org.misqzy.flectonegrowth"
    version = providers.gradleProperty("pluginVersion").get()

    repositories {
        mavenCentral()
    }
}

subprojects {
    // Skip intermediate container projects (e.g. :minecraft) so Gradle doesn't emit empty stray JARs.
    if (subprojects.isNotEmpty()) return@subprojects

    apply(plugin = "java")

    java {
        toolchain.languageVersion.set(JavaLanguageVersion.of(providers.gradleProperty("javaVersion").get().toInt()))
    }

    // Centralized here rather than per-module: every module with hand-written
    // Java source (core, minecraft/bukkit, minecraft/velocity) benefits from
    // the same boilerplate reduction, and a single version avoids the three
    // modules drifting out of sync with each other.
    dependencies {
        "compileOnly"("org.projectlombok:lombok:${rootProject.findProperty("lombokVersion")}")
        "annotationProcessor"("org.projectlombok:lombok:${rootProject.findProperty("lombokVersion")}")
    }

    tasks.withType<JavaCompile> {
        options.encoding = "UTF-8"
        options.release.set(providers.gradleProperty("javaVersion").get().toInt())
    }

    tasks.withType<ProcessResources> {
        filteringCharset = "UTF-8"
    }

    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }

    // Single source of truth for the plugin version is the `pluginVersion`
    // gradle property (see `allprojects` above). plugin.yml picks it up via
    // ProcessResources token expansion, but that mechanism only reaches
    // `src/main/resources` - some modules also need the version as a real
    // Java compile-time constant (Velocity's `@Plugin(version = ...)`
    // annotation requires one; annotations can't take arbitrary runtime
    // expressions). This generates a tiny `BuildVersion` class per module
    // that needs it, from the same property, so there is exactly one place
    // (`gradle.properties`) anyone ever edits the version.
    val buildVersionPackages = mapOf(
        "core" to "org.misqzy.flectonegrowth.common",
        "bukkit" to "org.misqzy.flectonegrowth.bukkit",
        "velocity" to "org.misqzy.flectonegrowth.velocity",
    )
    val distributablePlatforms = setOf("bukkit", "velocity")
    buildVersionPackages[project.name]?.let { packageName ->
        val outputDir = layout.buildDirectory.dir("generated/sources/buildVersion/java/main")
        val generateBuildVersion = tasks.register("generateBuildVersion") {
            val version = project.version.toString()
            inputs.property("version", version)
            outputs.dir(outputDir)
            doLast {
                val packageDir = outputDir.get().dir(packageName.replace('.', '/')).asFile
                packageDir.mkdirs()
                packageDir.resolve("BuildVersion.java").writeText(
                    """
                    package $packageName;

                    /** Generated from the {@code pluginVersion} gradle property - do not edit by hand. */
                    public final class BuildVersion {
                        public static final String VERSION = "$version";
                        private BuildVersion() {}
                    }
                    """.trimIndent()
                )
            }
        }
        extensions.getByType<JavaPluginExtension>().sourceSets["main"].java.srcDir(generateBuildVersion)
    }

    // Gradle's default jar/shadowJar output name is the project's own
    // directory name - with the core/minecraft/{platform} layout that's
    // just "bukkit.jar", "velocity.jar", etc, which is far too generic for a
    // jar someone drops into a plugins/ folder alongside a dozen others.
    // Applies to each platform listed in `distributablePlatforms` above.
    if (distributablePlatforms.contains(project.name)) {
        extensions.configure<BasePluginExtension> {
            archivesName.set("FlectoneGrowth-${project.name.replaceFirstChar(Char::uppercase)}")
        }
    }
}
