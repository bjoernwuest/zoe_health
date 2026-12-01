plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "app.zoelogger"
    compileSdk = 34
    defaultConfig {
        applicationId = "app.zoelogger"
        minSdk = 31
        targetSdk = 34
        // CI sets these from the git tag (v0.2 -> 0.2) and the run number, so each release can update the last
        versionCode = System.getenv("ZOE_VERSION_CODE")?.toIntOrNull() ?: 1
        versionName = System.getenv("ZOE_VERSION") ?: "0.1-dev"
    }
    val keystore = System.getenv("ZOE_KEYSTORE")
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = file(keystore)
            storePassword = System.getenv("ZOE_KEYSTORE_PASSWORD")
            keyAlias = "zoe"
            keyPassword = System.getenv("ZOE_KEYSTORE_PASSWORD")
        }
    }
    buildTypes {
        // without the release key (local builds) the release APK falls back to the debug key
        release { isMinifyEnabled = false; signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug") }
    }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")   // real org.json for JVM tests (Android's is a stub there)
}
