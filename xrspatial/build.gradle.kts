// Vendored from github.com/AlexSKuznetsov/rayneo-x3-spatial-sdk v0.3.1 (Apache-2.0, see LICENSE/NOTICE):
// xrspatial-core + xrspatial merged into one module. 6DoF SLAM head pose on RayNeo X3 Pro via its OpenXR runtime.
plugins { id("com.android.library") }

// RayNeo OpenXR ARDK 1.1.2 Android libraries (not redistributable). Compile-only here; the app packages them.
val rayneoSdkDir = rootProject.file("vendor/rayneo-sdk-1.1.2")
val extractRayneoClasses by tasks.registering(Copy::class) {
    from(zipTree(rayneoSdkDir.resolve("RayNeoSDK-client.aar"))) { include("classes.jar") }
    into(layout.buildDirectory.dir("rayneo-client"))
}

android {
    namespace = "io.github.alexskuznetsov.xrspatial"
    compileSdk = 36
    ndkVersion = "27.0.12077973"
    defaultConfig {
        minSdk = 30
        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild { cmake { arguments += "-DANDROID_STL=c++_shared" } }
        consumerProguardFiles("consumer-rules.pro")
    }
    externalNativeBuild { cmake { path = file("src/main/cpp/CMakeLists.txt"); version = "3.22.1" } }
    compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
}

tasks.named("preBuild") { dependsOn(extractRayneoClasses) }

dependencies {
    compileOnly(files(layout.buildDirectory.file("rayneo-client/classes.jar")))
}
