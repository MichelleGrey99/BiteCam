plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// GitHub Actions passes the build number and repository name in automatically.
val buildNumber = (project.findProperty("buildNumber") as String?)?.toIntOrNull() ?: 1
val githubRepo = (project.findProperty("githubRepo") as String?) ?: "MichelleGrey99/BiteCam"

android {
    namespace = "com.michelle.bitecam"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.michelle.bitecam"
        minSdk = 30
        targetSdk = 35
        versionCode = buildNumber
        versionName = "1.0.$buildNumber"
        buildConfigField("String", "GITHUB_REPO", "\"$githubRepo\"")
    }

    // One fixed signing key, so every new version installs over the old one.
    signingConfigs {
        create("bitecam") {
            storeFile = file("bitecam.jks")
            storePassword = "bitecam2026"
            keyAlias = "bitecam"
            keyPassword = "bitecam2026"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("bitecam")
        }
        debug {
            signingConfig = signingConfigs.getByName("bitecam")
        }
    }

    buildFeatures { buildConfig = true }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    lint {
        checkReleaseBuilds = false
        abortOnError = false
    }
}
