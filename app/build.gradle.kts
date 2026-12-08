plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.cgparanoia.giveawaytracker"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cgparanoia.giveawaytracker"
        minSdk = 26
        targetSdk = 35
        // Build 24: explicitly dismiss close confirmation on either action.
        versionCode = 24
        versionName = "1.1"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
