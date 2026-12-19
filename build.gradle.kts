import java.time.LocalDate

plugins {
    kotlin("jvm") version "2.4.21"
    id("com.gradleup.shadow") version "9.6.1"
    id("com.diffplug.spotless") version "8.12.0"
    application
}

group = "com.github.penemue"
version = "1.0.0"

repositories {
    mavenCentral()
}

dependencies {
    // Server-only part of the official MCP Kotlin SDK (transitively brings kotlinx-io, kotlinx-serialization, ktor).
    implementation("io.modelcontextprotocol:kotlin-sdk-server:0.16.0")

    testImplementation(kotlin("test"))
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

java {
    sourceCompatibility = JavaVersion.VERSION_21
    targetCompatibility = JavaVersion.VERSION_21
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_21)
    }
}

// Apache 2.0 license header on every source file; `spotlessCheck` runs as part of `check`.
// Copyright years: just the first year in its first year, "2026 - <current>" afterwards.
val copyrightFirstYear = 2026
val currentYear = LocalDate.now().year
val copyrightYears = if (currentYear == copyrightFirstYear) "$copyrightFirstYear" else "$copyrightFirstYear - $currentYear"
val licenseHeaderText = rootProject.file("gradle/license-header.txt").readText()
    .replace("\$COPYRIGHT_YEARS", copyrightYears)

spotless {
    kotlin {
        target("src/**/*.kt")
        licenseHeader(licenseHeaderText)
    }
    java {
        target("src/**/*.java")
        licenseHeader(licenseHeaderText)
    }
}

val mainClassFqn = "com.github.penemue.slackleanmcp.MainKt"

application {
    mainClass = mainClassFqn
}

tasks.named<JavaExec>("run") {
    standardInput = System.`in`
}

// Fat jar runnable via `java -jar build/libs/slack-lean-mcp-all.jar`.
tasks.shadowJar {
    archiveFileName.set("slack-lean-mcp-all.jar")
    archiveVersion.set("")
    mergeServiceFiles()
    manifest {
        attributes("Main-Class" to mainClassFqn)
    }
    // Signature files and JPMS descriptors from dependencies are meaningless in a classpath fat jar.
    exclude("META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA")
    exclude("module-info.class")
    exclude("META-INF/versions/*/module-info.class")
}

tasks.jar {
    manifest {
        attributes("Main-Class" to mainClassFqn)
    }
}

tasks.test {
    useJUnitPlatform()
}
