import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Accuracy test runner: the real engine + the real llama.cpp bridge, on a desktop CPU.
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}
kotlin { compilerOptions { jvmTarget.set(JvmTarget.JVM_17) } }

dependencies {
    implementation(project(":engine"))
    implementation("org.xerial:sqlite-jdbc:3.50.3.0")
    implementation("org.apache.pdfbox:pdfbox:2.0.32")
}

application { mainClass.set("docre.eval.MainKt") }
