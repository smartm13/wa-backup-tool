// Intentionally declares NO plugins, not even with `apply false`:
//  - AGP 8.9.x must never be loaded when only the JVM core modules are built (JDK 24 daemon).
//  - The Kotlin Gradle plugin must live in the same classloader as AGP for :app to work. Loading it
//    here (parent classloader) while AGP is only in :app fails with NoClassDefFoundError.
// Every module applies its own plugins through the aliases in gradle/libs.versions.toml.
