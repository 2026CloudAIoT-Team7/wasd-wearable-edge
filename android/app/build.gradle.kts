plugins {
    alias(libs.plugins.android.application)
    id("com.chaquo.python") version "17.2.0"
}

android {
    namespace = "com.wasd.detection"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.wasd.detection"
        minSdk = 29
        targetSdk = 37
        versionCode = 23
        versionName = "1.22"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    packaging.resources.merges += setOf("META-INF/LICENSE.md")
}

// Check out the Python repository next to wasd.EM_Device, or pass -PobjectDetectedInfoDir=...
val upstream = rootProject.file(providers.gradleProperty("objectDetectedInfoDir")
    .getOrElse("../../object-detected-info"))
chaquopy {
    defaultConfig {
        version = "3.12"
        providers.gradleProperty("detectionBuildPython").orNull?.let { buildPython(it) }
        pip { install("numpy==1.26.2") }
    }
    sourceSets.getByName("main") {
        srcDir(upstream)
        include("object_detected_info/**/*.py", "examples/example_window.py", "android_risk.py",
            "Risk_level_algorithm/**/*.py", "Risk_level_algorithm/README.md")
    }
}

// Fail the detection build early if the separate checkout is missing.
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("PythonSources") }.configureEach {
    inputs.file(upstream.resolve("object_detected_info/__init__.py"))
    inputs.file(upstream.resolve("examples/example_window.py"))
}

dependencies {
    implementation(project(":camudp"))
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.22.0")
    implementation("org.eclipse.paho:org.eclipse.paho.client.mqttv3:1.2.5")
    implementation("org.bouncycastle:bctls-jdk18on:1.87")
    implementation("org.bouncycastle:bcprov-jdk18on:1.87")
    // Use Espressif's protobuf messages with this app's BLE transport and UI.
    implementation("com.github.espressif:esp-idf-provisioning-android:lib-2.4.4") {
        isTransitive = false
    }
    implementation("com.google.protobuf:protobuf-javalite:3.25.5")
    testImplementation(libs.junit)
    testImplementation("org.json:json:20160810")
}
