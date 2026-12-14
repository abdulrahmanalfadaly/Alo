import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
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
    ?: "abdulrahmanalfadaly/jum3a-translator"

android {
    namespace = "com.jum3a.livetranslate"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.jum3a.livetranslate"
        minSdk = 26
        targetSdk = 36
        versionCode = buildNumber
        versionName = appVersion
        buildConfigField("String", "UPDATE_REPO", "\"$updateRepo\"")
    }

    signingConfigs {
        create("release") {
            val storePath = signingValue("storeFile", "SIGNING_STORE_FILE")
            if (storePath != null) {
                storeFile = rootProject.file(storePath)
                storePassword = signingValue("storePassword", "SIGNING_STORE_PASSWORD")
                keyAlias = signingValue("keyAlias", "SIGNING_KEY_ALIAS")
                keyPassword = signingValue("keyPassword", "SIGNING_KEY_PASSWORD")
            } else if (isCi) {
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
    val composeBom = platform("androidx.compose:compose-bom:2026.03.01")
    implementation(composeBom)
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("androidx.core:core-ktx:1.17.0")
    implementation("androidx.activity:activity-compose:1.12.4")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    // HTTP for Groq, Claude and updates (Claude is called directly: no SDK, keeps the app small).
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
    testImplementation(composeBom)
    testImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    testImplementation("org.robolectric:robolectric:4.18.1")
    testImplementation("io.github.takahirom.roborazzi:roborazzi:1.82.0")
    testImplementation("io.github.takahirom.roborazzi:roborazzi-compose:1.82.0")
    // Real org.json for unit tests (Android's copy is only a stub off-device).
    testImplementation("org.json:json:20240303")
}

// The live translation test (only runs when GROQ_API_KEY is set) prints its translations.
tasks.withType<Test>().configureEach {
    if (!System.getenv("GROQ_API_KEY").isNullOrBlank()) testLogging.showStandardStreams = true
    System.getenv("SCREENSHOTS")?.let {
        environment("SCREENSHOTS", it)
        systemProperty("roborazzi.test.record", "true")
    }
}
