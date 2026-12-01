pluginManagement {
    includeBuild("build-logic")
    repositories {
        gradlePluginPortal()
        mavenCentral()
    }
}

plugins {
    id("org.gradle.toolchains.foojay-resolver-convention") version "1.0.0"
}

rootProject.name = "nativegen"

include("annotations", "sweety-ksp-core", "processor", "nativegen-runtime", "nativegen-spi", "fnv-plugin")
include("native:cpp", "native:rust")
include("examples:hash", "examples:mathops", "examples:buffer")

