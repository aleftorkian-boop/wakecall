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
        versionCode = 7
        versionName = "1.6"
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
    kotlinOptions { jvmTarget = "17" }
}
