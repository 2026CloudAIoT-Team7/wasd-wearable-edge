plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.wasd.sensors"
    compileSdk = 37

    defaultConfig {
        applicationId = "com.wasd.sensors"
        minSdk = 29
        targetSdk = 37
        versionCode = 1
        versionName = "1.0"
    }

    buildFeatures {
        viewBinding = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
}
