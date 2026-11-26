plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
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
        compose = true
    }

    packaging {
        resources.excludes += setOf("/META-INF/{AL2.0,LGPL2.1}")
    }
}

dependencies {
    // Pure-JVM stitching core (dev.longshot.core): no android.* inside, unit
    // tested on CI without an emulator.
    implementation(project(":core"))

    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    // Compose UI for the post flow. Versions pinned to what is actually
    // published; the BOM keeps compose artifacts consistent with each other.
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation(platform("androidx.compose:compose-bom:2024.10.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Unit tests for the pure-JVM parts of the app module (string parity, seam
    // dialog triggers). No Robolectric, no emulator: they read res/ XML directly.
    testImplementation("junit:junit:4.13.2")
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
    // The app module's own unit tests were NOT running: only :core:test was hooked,
    // so the i18n parity checks and the seam-dialog tests never executed on CI.
    // testDebugUnitTest is the task that compiles and runs app/src/test.
    dependsOn(":app:testDebugUnitTest")
}

// Print per-test results. The core module has this; the app module did not, so its
// tests ran silently and the log looked like they had not executed at all.
tasks.withType<Test>().configureEach {
    testLogging {
        events("passed", "skipped", "failed")
        showStandardStreams = true
    }
}
