plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "FlectoneGrowth"

include("core")
include("minecraft:bukkit")
include("minecraft:velocity")
