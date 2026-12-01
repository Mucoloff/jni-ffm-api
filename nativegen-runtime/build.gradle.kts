plugins {
    `java-library`
    id("maven-publish")
}

java {
    toolchain {
        languageVersion.set(JavaLanguageVersion.of(21))
    }
}

publishing {
    publications {
        create<MavenPublication>("maven") { from(components["java"]) }
    }
}
<<<<<<< HEAD

// Runtime support shared by every project using the framework: binding/backend
// selection, native library loading, off-heap memory helpers and object pooling.
// No project-specific (e.g. FNV) code lives here.

dependencies {
    compileOnly("org.jetbrains:annotations:24.1.0")
}


=======
>>>>>>> wip/mac-local
