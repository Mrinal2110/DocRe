// Plugins go on the root classpath so the Kotlin plugin can see the Android plugin.
// The Android plugin is only added where an Android SDK exists, so engine tests run anywhere.
buildscript {
    repositories {
        mavenCentral()
        google()
    }
    dependencies {
        classpath("org.jetbrains.kotlin:kotlin-gradle-plugin:2.3.0")
        if (System.getenv("ANDROID_HOME") != null || file("local.properties").exists()) {
            classpath("com.android.tools.build:gradle:8.13.2")
        }
    }
}
