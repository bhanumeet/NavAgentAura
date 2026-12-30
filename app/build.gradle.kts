import java.util.Properties

plugins {
    id("com.android.application")
}

// The OpenAI key lives in local.properties (gitignored), never in source.
val localProps = Properties().apply {
    rootProject.file("local.properties").takeIf { it.exists() }?.inputStream()?.use { load(it) }
}

android {
    namespace = "com.navagent.aura"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.navagent.aura"
        minSdk = 32
        targetSdk = 36
        versionCode = 1
        versionName = "0.1"
        buildConfigField("String", "OPENAI_API_KEY", "\"${localProps.getProperty("OPENAI_API_KEY", "")}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    // One codebase, two glasses. Shared logic lives in src/main; device UI/tracking per flavor.
    flavorDimensions += "device"
    productFlavors {
        create("aura") {
            dimension = "device"
            // The Aura dev kit runs Android 14 (API 34); XREAL's docs say 35, which would not install.
            minSdk = 34
        }
        create("rayneo") {
            dimension = "device"
            // RayNeo X3 Pro runs Android 12 (API 32).
            minSdk = 32
            ndk { abiFilters += "arm64-v8a" }
        }
    }

    // The RayNeo SDK loads its native libraries from nativeLibraryDir, so they must be extracted.
    packaging { jniLibs.useLegacyPackaging = true }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

kotlin {
    jvmToolchain(21)
}

dependencies {
    "auraImplementation"("androidx.xr.arcore:arcore:1.0.0")
    "auraImplementation"("androidx.xr.runtime:runtime:1.0.0")

    // RayNeo Mercury Android SDK (temple touchpad gestures); copied from the RayNeo SDK demo.
    "rayneoImplementation"(files("libs/MercuryAndroidSDK.aar"))
    // 6DoF SLAM head pose through the X3 Pro OpenXR runtime (vendored xrspatial + RayNeo ARDK 1.1.2 libs).
    "rayneoImplementation"(project(":xrspatial"))
    "rayneoImplementation"(files("../vendor/rayneo-sdk-1.1.2/RayNeoSDK-client.aar", "../vendor/rayneo-sdk-1.1.2/RayNeoOpenXRLoader.aar"))
    "rayneoImplementation"("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    "rayneoImplementation"("androidx.lifecycle:lifecycle-runtime-ktx:2.9.4")
    "rayneoImplementation"("androidx.fragment:fragment-ktx:1.8.9")
    "rayneoImplementation"("androidx.recyclerview:recyclerview:1.4.0")
    "rayneoImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.activity:activity-ktx:1.13.0")
    implementation("androidx.appcompat:appcompat:1.8.0")

    val camerax = "1.7.0"
    implementation("androidx.camera:camera-core:$camerax")
    implementation("androidx.camera:camera-camera2:$camerax")
    implementation("androidx.camera:camera-lifecycle:$camerax")
    implementation("androidx.camera:camera-view:$camerax")

    testImplementation("junit:junit:4.13.2")
}
