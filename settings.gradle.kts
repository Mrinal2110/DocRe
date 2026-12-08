pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        mavenCentral()
        google()
    }
}

rootProject.name = "DocRe"
include(":engine")
// The Android app needs the Android SDK. Skip it where there is none (engine-only test runs).
if (System.getenv("ANDROID_HOME") != null || file("local.properties").exists()) {
    include(":app")
}
include(":eval")
