import java.util.Properties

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
        versionCode = 2
        versionName = "1.1.0"
    }

    // ------------------------------------------------------------------ signing
    //
    // The release key is NEVER committed. It is read from a `keystore.properties`
    // file (gitignored) or, in CI, from environment variables. A previous version
    // shipped a PKCS12 keystore inside the repo and used it for RELEASE builds too,
    // which meant anyone who cloned the repo could sign an APK that the platform
    // treated as an update to ours. That key is gone: it was removed from the
    // working tree and from every commit in history.
    //
    // Debug builds keep the standard debug keystore that AGP generates per-machine
    // (~/.android/debug.keystore). That file is not in the repo and is not a
    // release identity, so commits from different machines are not interchangeable
    // — which is fine, because debug APKs are never distributed.
    // `java.util.Properties` written inline inside `android { }` is ambiguous there
    // (Gradle exposes a `java` extension), so the type is imported at the top of
    // this file and referred to by its simple name.
    val keystoreProps = Properties()
    val propsFile = rootProject.file("keystore.properties")
    if (propsFile.exists()) {
        propsFile.inputStream().use { stream -> keystoreProps.load(stream) }
    }
    fun signingValue(prop: String, env: String): String? =
        keystoreProps.getProperty(prop)?.takeIf { it.isNotBlank() } ?: System.getenv(env)

    // Environment variable names are the contract with CI (.github/workflows/
    // build-longshot.yml sets exactly these four). `keystore.properties` is the
    // local convenience path and is gitignored; CI only ever uses the env vars.
    val releaseStore = signingValue("storeFile", "RELEASE_KEYSTORE_PATH")
    val releaseStorePassword = signingValue("storePassword", "RELEASE_KEYSTORE_PASSWORD")
    val releaseKeyAlias = signingValue("keyAlias", "RELEASE_KEY_ALIAS")
    val releaseKeyPassword = signingValue("keyPassword", "RELEASE_KEY_PASSWORD")

    signingConfigs {
        // Only created when a real key is configured, so a release build without one
        // must NOT silently fall back to the debug key.
        if (releaseStore != null && releaseStorePassword != null &&
            releaseKeyAlias != null && releaseKeyPassword != null
        ) {
            create("release") {
                storeFile = rootProject.file(releaseStore)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            // AGP's default debug keystore. Untracked, machine-local, never shipped.
        }
        release {
            // R8: shrink, obfuscate and strip unused resources. The app ships no
            // reflection-based framework, so the default AGP rules are sufficient;
            // the file below is the place to add any that are not.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // If no release key is configured the build stays unsigned (AGP's
            // behaviour) rather than borrowing the debug identity. CI builds
            // debug APKs, so this is the honest default for a public repo.
            signingConfig = signingConfigs.findByName("release")
        }
    }

    // APK filenames are what users see on the Releases page, so they carry the
    // product name, the version and the build type:
    //
    //     LongShot-v1.1.0-release.apk
    //     LongShot-v1.1.0-debug.apk
    //
    // The versionCode is deliberately NOT in the filename: it is a monotonic
    // integer for the platform, not something a reader needs. It stays in
    // defaultConfig, which is where the installer reads it from.
    android.applicationVariants.all {
        val v = versionName
        val buildType = name
        outputs.all {
            if (this is com.android.build.gradle.internal.api.ApkVariantOutputImpl) {
                outputFileName = "LongShot-v$v-$buildType.apk"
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

    // Robolectric runs Android classes on the JVM. It needs the compiled resources
    // (for @StringRes lookups through a real Context) and the merged manifest (for
    // the Activity/Application it instantiates), so both must be on its classpath.
    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            isReturnDefaultValues = true
        }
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
    // dialog triggers). No emulator: they read res/ XML directly.
    testImplementation("junit:junit:4.13.2")

    // Robolectric lets the REAL EditorViewModel run on the JVM: it supplies
    // android.graphics.Bitmap, android.util.Log, the lifecycle ViewModel and the
    // merged resources, without an emulator or a device. This is what removes the
    // "copied arithmetic" weakness from the flow tests.
    //
    // 4.16.1 is the newest 4.x line and supports SDK 36 / JDK 21. The arch and
    // androidx.test artifacts are what Robolectric needs to build an Activity and
    // read compiled resources.
    testImplementation("org.robolectric:robolectric:4.16.1")
    testImplementation("androidx.test:core:1.6.1")
    testImplementation("androidx.test.ext:junit:1.2.1")
    testImplementation("androidx.arch.core:core-testing:2.2.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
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
