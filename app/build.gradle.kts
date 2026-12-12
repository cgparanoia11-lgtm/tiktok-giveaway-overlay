plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val signingStoreFile = System.getenv("V2_GOBLIN_KEYSTORE_PATH")
val signingStorePassword = System.getenv("V2_GOBLIN_STORE_PASSWORD")
val signingKeyAlias = System.getenv("V2_GOBLIN_KEY_ALIAS")
val signingKeyPassword = System.getenv("V2_GOBLIN_KEY_PASSWORD")

// Rollback package build: preserve Build 557 source behavior while assigning a newer install version for safe in-place rollback.
// Recovery build: preserve Build 287 source while allowing an in-place update over build 320.
val goblinBuildNumber = maxOf(System.getenv("GOBLIN_BUILD_NUMBER")?.toIntOrNull() ?: 505, System.getenv("GITHUB_RUN_NUMBER")?.toIntOrNull() ?: 0, 321)

android {
    namespace = "com.cgparanoia.giveawaytracker"
    compileSdk = 35

    buildFeatures {
        buildConfig = true
    }

    defaultConfig {
        // Keep this ID unchanged so the APK installs as an update.
        applicationId = "com.cgparanoia.givvygoblin.v3"
        minSdk = 26
        targetSdk = 35
        versionCode = goblinBuildNumber
        versionName = "2.1.3"
        // GitHub Actions supplies the workflow run number for every APK build.
        // This is the user-facing Goblin build number shown in Settings > Info.
        buildConfigField("String", "GOBLIN_BUILD_NUMBER", "\"$goblinBuildNumber\"")
    }

    signingConfigs {
        create("v2GoblinRelease") {
            if (!signingStoreFile.isNullOrBlank()) {
                storeFile = file(signingStoreFile)
                storePassword = signingStorePassword
                keyAlias = signingKeyAlias
                keyPassword = signingKeyPassword
            }
        }
    }

    buildTypes {
        getByName("release") {
            signingConfig = signingConfigs.getByName("v2GoblinRelease")
            isMinifyEnabled = false
        }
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
