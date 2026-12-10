import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Accuracy test runner: the real engine and answer-finder model on a desktop CPU. Run: ./gradlew :eval:chatEval
plugins {
    id("org.jetbrains.kotlin.jvm")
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


tasks.register<JavaExec>("chatEval") {
    group = "verification"
    description = "Scores the chat answer layer part by part (needs the reader ONNX model and its vocab)."
    classpath = sourceSets["main"].runtimeClasspath
    mainClass.set("docre.eval.ChatEvalKt")
    args((project.findProperty("chatArgs") as String? ?: "").split(" ").filter { it.isNotBlank() })
    environment(System.getenv())
    jvmArgs("-Xmx3g")
}
