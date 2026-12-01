plugins {
    kotlin("jvm") version "2.3.20"
    id("maven-publish")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation("com.google.devtools.ksp:symbol-processing-api:2.3.8")
    compileOnly("com.squareup:javapoet:1.13.0")
    compileOnly("com.squareup:kotlinpoet:1.18.1")
}

publishing {
    publications {
        create<MavenPublication>("maven") { from(components["java"]) }
    }
}
