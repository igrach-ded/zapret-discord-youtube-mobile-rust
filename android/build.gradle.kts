// Top level build file for the Android port.
// Run with the system Android Gradle Plugin via Gradle (see .github/workflows/android.yml).

plugins {
    // Access the AGP + Kotlin Gradle Plugin via the plugin portal.
    id("com.android.application") version "8.7.3" apply false
    id("org.jetbrains.kotlin.android") version "2.0.21" apply false
}
