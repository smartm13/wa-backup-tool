import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

// Deliberately no jvmToolchain(): builds on whichever JDK runs Gradle (17 on CI, 24 locally).
java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
        // Compile against the JDK 11 API surface so newer JDK-only APIs cannot leak in.
        freeCompilerArgs.add("-Xjdk-release=11")
    }
}

dependencies {
    api(libs.kotlinx.serialization.json)
    implementation(libs.commons.compress)

    testImplementation(platform(libs.junit.bom))
    testImplementation(libs.junit.jupiter)
    testRuntimeOnly(libs.junit.platform.launcher)
}

val repoRoot: File = rootDir.parentFile

tasks.test {
    useJUnitPlatform()
    systemProperty("wabackup.repoRoot", repoRoot.absolutePath)
    // PythonInteropTest executes the CLI sources, so a CLI change must invalidate cached results.
    inputs.files(fileTree(repoRoot.resolve("cli/wa_backup")) { include("**/*.py") })
        .withPropertyName("pythonCliSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    // AndroidApiGuardTest scans the main sources of every core module.
    inputs.files(fileTree(rootDir.resolve("core")) { include("*/src/main/**/*.kt") })
        .withPropertyName("coreMainSources")
        .withPathSensitivity(PathSensitivity.RELATIVE)
    testLogging {
        events("passed", "skipped", "failed")
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
