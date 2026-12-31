import java.util.Properties

pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "wa-backup-android"

include(":core:format")
include(":core:engine")

// ---------------------------------------------------------------------------------------------
// :app needs AGP + an Android SDK, neither of which is required for the pure-JVM core modules.
// It is included only when platforms/android-35 is installed, or when -PincludeAndroidApp=true.
// ---------------------------------------------------------------------------------------------
val requiredPlatform = "android-35"

fun androidSdkCandidates(): List<File> {
    val fromLocalProperties = file("local.properties").takeIf { it.isFile }?.let { propsFile ->
        Properties().apply { propsFile.inputStream().use { load(it) } }.getProperty("sdk.dir")
    }
    return listOfNotNull(
        fromLocalProperties,
        providers.environmentVariable("ANDROID_HOME").orNull,
        providers.environmentVariable("ANDROID_SDK_ROOT").orNull,
    ).map { it.trim() }.filter { it.isNotEmpty() }.map { File(it) }
}

val appRequested = providers.gradleProperty("includeAndroidApp").orNull?.trim().toBoolean()
val sdkDetected = androidSdkCandidates().any { it.resolve("platforms/$requiredPlatform").isDirectory }

if (appRequested || sdkDetected) {
    if (file("app/build.gradle.kts").isFile) {
        include(":app")
    } else {
        logger.warn("Skipping :app because android/app/build.gradle.kts does not exist yet.")
    }
}
