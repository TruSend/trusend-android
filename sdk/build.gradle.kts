plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "ai.trusend.sdk"
    compileSdk = 37

    defaultConfig {
        // 24: `android.icu`, which counts the plural forms, appeared there.
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
    }

    buildFeatures.compose = true

    // The first does not finish on this Compose code (more than 10 minutes, no result). The others ask for newer versions:
    // these are held on purpose, see libs.versions.toml.
    lint.disable += listOf("ThreadConstraint", "GradleDependency", "NewerVersionAvailable")

}

kotlin {
    explicitApi()
}

dependencies {
    api(libs.coroutines.android)
    api(libs.androidx.fragment)
    implementation(libs.compose.foundation)
    implementation(libs.okhttp)

}
