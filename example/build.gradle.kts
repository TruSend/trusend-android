plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "ai.trusend.example"
    compileSdk = 37

    defaultConfig {
        applicationId = "ai.trusend.example"
        minSdk = 24
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
        // ./gradlew :example:installDebug -Ptrusend.appId=<your app id>
        resValue("string", "trusend_app_id", providers.gradleProperty("trusend.appId").getOrElse("YOUR_APP_ID"))
    }

    buildFeatures.resValues = true

    buildTypes {
        release {
            // The SDK's own R8 rules are checked by this build.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.getByName("debug")
        }
    }
}

dependencies {
    implementation(project(":sdk"))
}
