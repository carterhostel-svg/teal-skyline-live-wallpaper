plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}
android {
    namespace = "com.carterhostel.skyline"
    compileSdk = 34
    defaultConfig {
        applicationId = "com.carterhostel.skyline"
        minSdk = 26
        targetSdk = 34
        // each CI build gets a higher number, so Android treats the new APK as an update of the installed app
        val run = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = run
        versionName = "1.$run"
        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a") }   // real phones only; halves the download
    }
    // one fixed signing key for every build, so new APKs install over the old one instead of needing an uninstall
    signingConfigs {
        create("fixed") {
            storeFile = file("skyline.keystore")
            storePassword = "skyline-wallpaper"
            keyAlias = "skyline"
            keyPassword = "skyline-wallpaper"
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

dependencies {
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
    implementation("com.google.mlkit:image-labeling:17.0.9")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.19.2")
    implementation("androidx.core:core:1.12.0")
}
