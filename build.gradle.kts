plugins {
    id("org.jetbrains.kotlin.android") version "2.3.0" apply false
    id("org.jetbrains.kotlin.jvm") version "2.3.0" apply false
}
// The Android Gradle plugin is declared in app/build.gradle.kts, so engine tests run without the Android SDK.
