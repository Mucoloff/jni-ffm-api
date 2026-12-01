plugins {
    kotlin("jvm") version "2.3.20"
    id("maven-publish")
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    implementation(project(":annotations"))
    implementation(project(":sweety-ksp-core"))
    implementation(project(":nativegen-spi"))
    implementation("com.google.devtools.ksp:symbol-processing-api:2.3.8")

    testImplementation(project(":sweety-ksp-core"))
    testImplementation(project(":annotations"))
    testImplementation(platform("org.junit:junit-bom:5.11.4"))
    testImplementation("org.junit.jupiter:junit-jupiter")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.withType<Test>().configureEach {
    useJUnitPlatform()
}

publishing {
    publications {
        create<MavenPublication>("maven") { from(components["java"]) }
    }
}
