plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.brad.meteorcatch"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.flashcatch.camera"
        minSdk = 29
        targetSdk = 35
        versionCode = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionName = "1.8." + (System.getenv("GITHUB_RUN_NUMBER") ?: "0")
        // Test builds have a hidden Free/Pro switch (tap the version 7 times in Settings).
        // A Play Store build sets FLASHCATCH_STORE_BUILD=true, which removes it.
        buildConfigField("boolean", "TEST_TOOLS",
            (System.getenv("FLASHCATCH_STORE_BUILD") != "true").toString())
    }

    buildFeatures {
        buildConfig = true
    }

    // The signing key comes from GitHub secrets at build time and is never stored in the repo.
    // Without it (a local build), the release falls back to the debug key.
    val keystorePath: String? = System.getenv("SIGNING_KEYSTORE_PATH")
    signingConfigs {
        if (keystorePath != null) {
            create("sideload") {
                storeFile = file(keystorePath)
                storeType = "pkcs12"
                storePassword = System.getenv("SIGNING_PASSWORD")
                keyAlias = "meteorcatch"
                keyPassword = System.getenv("SIGNING_PASSWORD")
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = false
            signingConfig = if (keystorePath != null) signingConfigs.getByName("sideload")
            else signingConfigs.getByName("debug")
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
