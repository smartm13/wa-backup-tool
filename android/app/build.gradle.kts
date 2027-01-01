plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

/** A Gradle property (`-PNAME=…`) or an environment variable. CI passes secrets that do not exist as "". */
fun buildSetting(name: String): String? =
    listOf(providers.gradleProperty(name), providers.environmentVariable(name))
        .firstNotNullOfOrNull { setting -> setting.orNull?.takeIf { it.isNotBlank() } }

fun requiredSetting(name: String): String =
    buildSetting(name) ?: throw GradleException("WA_KEYSTORE_PATH is set, so $name is needed too.")

// A wrong path must not silently produce a debug-signed release.
val releaseKeystore: File? = buildSetting("WA_KEYSTORE_PATH")?.let { path ->
    rootProject.file(path).also { if (!it.isFile) throw GradleException("WA_KEYSTORE_PATH is not a file: $it") }
}

android {
    namespace = "io.github.smartm13.wabackup.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "io.github.smartm13.wabackup"
        minSdk = 30
        targetSdk = 35
        versionCode = buildSetting("WA_VERSION_CODE")?.toInt() ?: 1
        versionName = buildSetting("WA_VERSION_NAME") ?: "0.1.0"
    }

    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = requiredSetting("WA_KEYSTORE_PASSWORD")
                keyAlias = requiredSetting("WA_KEY_ALIAS")
                keyPassword = requiredSetting("WA_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            // Android refuses unsigned APKs, so without a release key this falls back to the debug key. Updates
            // only install over an APK with the same key, and every machine has its own debug key.
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
            // R8 also drops the thousands of unused icons in material-icons-extended.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    lint {
        checkDependencies = true
        abortOnError = false
    }
}

dependencies {
    implementation(project(":core:format"))
    implementation(project(":core:engine"))

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.androidx.browser)
    implementation(libs.kotlinx.coroutines.android)
}
