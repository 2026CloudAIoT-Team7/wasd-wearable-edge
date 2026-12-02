plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.chaquopy)
}

apply(from = rootProject.file("gradle/walking-app.gradle"))

android.defaultConfig {
    applicationId = "com.wasd.detection"
    versionCode = 23
    versionName = "1.22"
}

dependencies {
    testImplementation(libs.junit)
    testImplementation("org.json:json:20160810")
}
