plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.longshot"
    compileSdk = 36

    defaultConfig {
        applicationId = "dev.longshot"
        // AccessibilityService.takeScreenshot() was added in Android 11.
        minSdk = 30
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"
    }

    signingConfigs {
        // Stable key checked into the repo so every CI run produces an APK
        // signed by the SAME key — otherwise Android refuses to upgrade an
        // installed build ("app not installed" / Play Protect blocks update).
        create("longshot") {
            storeFile = file("longshot-debug.p12")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
    }

    buildTypes {
        debug {
            signingConfig = signingConfigs.getByName("longshot")
        }
        release {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("longshot")
        }
    }

    // Debug APK filename carries version + code so downloaded artifacts are
    // self-describing: longshot-v1.0.0-1-debug.apk
    android.applicationVariants.all {
        val v = versionName
        val c = versionCode
        outputs.all {
            if (this is com.android.build.gradle.internal.api.ApkVariantOutputImpl) {
                outputFileName = "longshot-v$v-$c-$name.apk"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        viewBinding = true
    }
}

dependencies {
    // Pure-JVM stitching core (dev.longshot.core): no android.* inside, unit
    // tested on CI without an emulator.
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
}

// The existing CI pipeline runs exactly one Gradle command: `assembleDebug`.
// That compiles the core module but never runs its tests, so a green build said
// nothing about the stitcher. Hooking the core test task into assembleDebug makes
// the pipeline that already exists verify the algorithm too, without touching
// .github/workflows (which this project does not modify).
//
// A failing core test now fails the build: that is the point.
tasks.matching { it.name == "assembleDebug" || it.name == "assembleRelease" }.configureEach {
    dependsOn(":core:test")
}
