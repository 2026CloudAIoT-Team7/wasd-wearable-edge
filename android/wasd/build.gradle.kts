plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.chaquopy)
}

apply(from = rootProject.file("gradle/walking-app.gradle"))

android {
    defaultConfig {
        applicationId = "com.wasd.mobile"
        versionCode = 1
        versionName = "1.0"
    }
    sourceSets.getByName("main") {
        kotlin.directories += "../app/src/main/java"
        res.directories += "../app/src/main/res"
        assets.directories += "../app/src/main/assets"
    }
}
