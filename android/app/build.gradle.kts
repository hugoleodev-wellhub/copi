plugins {
    alias(libs.plugins.android.application)
}

android {
    namespace = "com.copi.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.copi.android"
        minSdk = 29
        targetSdk = 36
        versionCode = 1
        versionName = "0.1.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    // `:sync` exposes `:protocol` through `api`, so `ClipboardMessage` & co. are visible here too.
    implementation(project(":sync"))
}
