import java.util.Properties

plugins {
    id("com.android.application")
}

// Release signing key, kept out of version control. See keystore.properties.example.
val keystore = rootProject.file("keystore.properties").takeIf { it.exists() }?.let { file ->
    Properties().apply { file.inputStream().use(::load) }
}

android {
    namespace = "dev.kurucan.vision"
    compileSdk = 37

    defaultConfig {
        applicationId = "dev.kurucan.vision"
        minSdk = 29 // Android 10 / EMUI 12 (Huawei Mate 10).
        targetSdk = 35
        versionCode = 26
        versionName = "1.25-mate10-r323"
        // Release build ships arm64-v8a (Kirin 970).
        ndk { abiFilters += listOf("arm64-v8a") }
    }
    signingConfigs {
        if (keystore != null) create("release") {
            storeFile = rootProject.file(keystore.getProperty("storeFile"))
            storePassword = keystore.getProperty("storePassword")
            keyAlias = keystore.getProperty("keyAlias")
            keyPassword = keystore.getProperty("keyPassword")
        }
    }
    buildTypes {
        debug { ndk { abiFilters += "x86_64" } }
        release {
            isMinifyEnabled = false
            // Without keystore.properties the release build falls back to the debug key so it can still be
            // installed locally. Never distribute an APK signed with the debug key.
            signingConfig = signingConfigs.getByName(if (keystore != null) "release" else "debug")
        }
    }
    buildFeatures { aidl = true; buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.13.1")
    val camerax = "1.6.2"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")
    testImplementation("junit:junit:4.13.2")
}
