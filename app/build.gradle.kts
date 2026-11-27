plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "uz.ovoz.ime"
    compileSdk = 34

    defaultConfig {
        applicationId = "uz.ovoz.ime"
        minSdk = 26
        targetSdk = 34
        versionCode = 10
        versionName = "0.10"

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // Doimiy imzo kaliti: har safar bir xil kalit bilan imzolanadi, shuning
    // uchun yangi versiya eskisining ustiga to'g'ridan-to'g'ri o'rnatiladi.
    signingConfigs {
        create("ovoz") {
            storeFile = rootProject.file("keystore/ovoz.p12")
            storeType = "PKCS12"
            storePassword = "ovozime2026"
            keyAlias = "ovoz"
            keyPassword = "ovozime2026"
        }
    }

    buildTypes {
        getByName("debug") {
            signingConfig = signingConfigs.getByName("ovoz")
        }
        release {
            isMinifyEnabled = false
        }
    }
}

dependencies {
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.17.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
