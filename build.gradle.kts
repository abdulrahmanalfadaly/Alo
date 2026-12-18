plugins {
    alias(libs.plugins.android.application) apply false
    // AGP 9 compiles Kotlin itself; this only pins the Kotlin version so it matches the Compose compiler.
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

// OneDrive locks and "frees up" files while Gradle is writing them, which breaks builds at random.
// When the project lives in OneDrive, keep build output in ~/.gradle-builds instead (source stays put).
if (rootDir.absolutePath.contains("OneDrive", ignoreCase = true)) {
    val outside = File(System.getProperty("user.home"), ".gradle-builds/${rootProject.name}")
    allprojects {
        layout.buildDirectory.set(File(outside, if (this == rootProject) "root" else name))
    }
}
