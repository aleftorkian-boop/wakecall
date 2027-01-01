plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.alef.wakecall"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.alef.wakecall"
        minSdk = 27
        targetSdk = 34
        versionCode = 75
        versionName = "13.2"
    }
    signingConfigs {
        create("fixed") {
            storeFile = file("wakecall.keystore")
            storePassword = "wakecall"
            keyAlias = "wakecall"
            keyPassword = "wakecall"
        }
    }
    buildTypes {
        getByName("debug") { signingConfig = signingConfigs.getByName("fixed") }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    // Gemma's library is large; only this phone's processor type is needed.
    defaultConfig { ndk { abiFilters += "arm64-v8a" } }
}

kotlin { compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) } }

dependencies {
    implementation("com.google.ai.edge.litertlm:litertlm-android:0.19.1") // Gemma on the phone; 0.18 can't read the current model file
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
}
