pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

plugins {
    id("com.android.application") version "8.11.1" apply false
    id("org.jetbrains.kotlin.android") version "2.2.20" apply false
    id("org.jetbrains.kotlin.jvm") version "2.2.20" apply false
    // Compose with Kotlin 2.x needs its own compiler plugin; without this the
    // build fails with "Compose Compiler plugin is required".
    id("org.jetbrains.kotlin.plugin.compose") version "2.2.20" apply false
}

rootProject.name = "longshot"
include(":app")
// Pure-JVM stitching core: no android.*, so its tests run on any CI runner with
// a JDK and no Android SDK. :app depends on it.
include(":core")
