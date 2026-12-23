import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// Signing: CI passes the keystore through environment variables; local builds read keystore.properties.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}
fun signingValue(propKey: String, envKey: String): String? =
    System.getenv(envKey)?.takeIf { it.isNotBlank() } ?: keystoreProps.getProperty(propKey)

val isCi = System.getenv("CI") == "true"
// buildNumber only orders releases for Android and the updater; people see appVersion.
val buildNumber = System.getenv("BUILD_NUMBER")?.toIntOrNull() ?: 1
val appVersion = System.getenv("APP_VERSION")?.takeIf { it.isNotBlank() } ?: (findProperty("appVersion") as String?) ?: "1.0"
val updateRepo = System.getenv("GITHUB_REPOSITORY")
    ?: (findProperty("updateRepo") as String?)
    ?: "abdulrahmanalfadaly/Alo"
// Repository where the app uploads its session and crash reports (with the user's own token), under
// diagnostics/. Abdo chose to keep them in the public Alo repository (2026-12-23); they were in the
// private alo-diagnostics before.
val diagRepo = (findProperty("diagRepo") as String?) ?: updateRepo

android {
    namespace = "com.jum3a.livetranslate"
    // Compose and OkHttp need the 37.1 APIs to compile; targetSdk still decides how the app behaves.
    compileSdk {
        version = release(37) { minorApiLevel = 1 }
    }

    defaultConfig {
        applicationId = "com.jum3a.livetranslate"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = appVersion
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
        buildConfigField("String", "DIAG_REPO", "\"$diagRepo\"")
    }

    signingConfigs {
        create("release") {
            val storePath = signingValue("storeFile", "SIGNING_STORE_FILE")
            if (storePath != null) {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD")
            } else if (isCi && gradle.startParameter.taskNames.any { it.contains("Release", ignoreCase = true) }) {
                // Only release builds need the key; CI test runs build debug only.
                throw GradleException("Release signing secrets are missing; refusing to build an APK that can't update the installed app.")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            val release = signingConfigs.getByName("release")
            signingConfig = if (release.storeFile != null) release else signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    // Screenshot tests render the real screens on the PC (Robolectric); they only run with SCREENSHOTS set.
    testOptions.unitTests.isIncludeAndroidResources = true
}

dependencies {
    val composeBom = platform(libs.compose.bom)
    implementation(composeBom)
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.ui.tooling.preview)
    debugImplementation(libs.compose.ui.tooling)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)

    implementation(libs.kotlinx.coroutines.android)
    // HTTP for Groq, Claude and updates (Claude is called directly: no SDK, keeps the app small).
    implementation(libs.okhttp)

    testImplementation(libs.junit)
    testImplementation(composeBom)
    testImplementation(libs.compose.ui.test.junit4)
    debugImplementation(libs.compose.ui.test.manifest)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    // Real org.json for unit tests (Android's copy is only a stub off-device).
    testImplementation(libs.json)
}

// The live translation test (only runs when GROQ_API_KEY is set) prints its translations.
tasks.withType<Test>().configureEach {
    if (!System.getenv("GROQ_API_KEY").isNullOrBlank()) testLogging.showStandardStreams = true
    System.getenv("SCREENSHOTS")?.let {
        environment("SCREENSHOTS", it)
        systemProperty("roborazzi.test.record", "true")
    }
}
