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
    implementation("com.microsoft.onnxruntime:onnxruntime:1.22.0")
}

application { mainClass.set("docre.eval.MainKt") }

// Second entry point: the answer-finder test (search + small extractive model, no language model).
tasks.register<JavaExec>("readerEval") {
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("docre.eval.ReaderEvalKt")
    args = (project.findProperty("readerArgs") as String? ?: "").split(" ").filter { it.isNotBlank() }
    environment(System.getenv())
}

tasks.register<JavaExec>("componentEval") {
    group = "verification"
    description = "Tests each answer stage separately (needs a reader ONNX model, the native bridge and an embedding model)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("docre.eval.ComponentEvalKt")
    args((project.findProperty("componentArgs") as String? ?: "").split(" ").filter { it.isNotBlank() })
    jvmArgs("-Xmx3g")
}

tasks.register<JavaExec>("chatEval") {
    group = "verification"
    description = "Scores the chat answer layer part by part (needs the reader ONNX model and its vocab)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("docre.eval.ChatEvalKt")
    args((project.findProperty("chatArgs") as String? ?: "").split(" ").filter { it.isNotBlank() })
    environment(System.getenv())
    jvmArgs("-Xmx3g")
}
