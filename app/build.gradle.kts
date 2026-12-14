plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.brad.meteorcatch"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.brad.meteorcatch"
        minSdk = 29
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.0." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
    }

    // One fixed key so each new build installs as an update over the last one.
    // This is a personal sideload key, not a Play Store key.
    signingConfigs {
        create("sideload") {
            storeFile = rootProject.file("keystore/meteorcatch.jks")
            storePassword = "meteorcatch"
            keyAlias = "meteorcatch"
            keyPassword = "meteorcatch"
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("sideload")
        }
        getByName("debug") {
            signingConfig = signingConfigs.getByName("sideload")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
