plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.compose)
    `maven-publish`
}

group = "ai.trusend"
version = "0.1.2"

android {
    namespace = "ai.trusend.sdk"
    compileSdk = 37

    defaultConfig {
        // 24: `android.icu`, which counts the plural forms, appeared there.
        minSdk = 24
        consumerProguardFiles("consumer-rules.pro")
        // What Compose asks for. Without this line every host app would have to compile against our `compileSdk`.
        aarMetadata.minCompileSdk = 35
    }

    buildFeatures.compose = true
    publishing.singleVariant("release") {
        withSourcesJar()
        withJavadocJar()
    }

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

publishing.publications.register<MavenPublication>("release") {
    artifactId = "sdk"
    afterEvaluate { from(components["release"]) }
    pom {
        name = "TruSend Android SDK"
        description = "Customer support chat for Android apps"
        url = "https://github.com/TruSend/trusend-android"
        licenses { license { name = "MIT"; url = "https://opensource.org/license/mit" } }
        developers { developer { name = "TruSend"; url = "https://trusend.ai" } }
        scm {
            url = "https://github.com/TruSend/trusend-android"
            connection = "scm:git:https://github.com/TruSend/trusend-android.git"
            developerConnection = "scm:git:ssh://git@github.com/TruSend/trusend-android.git"
        }
    }
}
