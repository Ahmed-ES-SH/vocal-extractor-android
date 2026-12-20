plugins {
    alias(libs.plugins.kotlin.jvm)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    // Same Java API (package ai.onnxruntime) as onnxruntime-android.
    // The app module brings the Android build; tests use the desktop build.
    compileOnly(libs.onnxruntime.jvm)
    api(libs.newpipe.extractor)
    api(libs.okhttp)
    api(libs.jump3r)

    testImplementation(libs.onnxruntime.jvm)
    testImplementation(libs.junit)
}

tasks.test {
    // The end-to-end model test only runs when the model path is given:
    //   ./gradlew :core:test -PmodelPath=/path/to/Kim_Vocal_2.onnx
    project.findProperty("modelPath")?.let { systemProperty("modelPath", it) }
    project.findProperty("testAudio")?.let { systemProperty("testAudio", it) }
    project.findProperty("bench")?.let { systemProperty("bench", it) }
    project.findProperty("quickModelPath")?.let { systemProperty("quickModelPath", it) }
    maxHeapSize = "2g"
    testLogging {
        events("passed", "failed", "skipped")
        showStandardStreams = true
        exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL
    }
}
