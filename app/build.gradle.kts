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
        versionCode = 1
        versionName = "1.0"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation("com.google.android.gms:play-services-mlkit-subject-segmentation:16.0.0-beta1")
}

// TEMP debug: surface compiler / dependency errors as GitHub annotations
val rawOut = java.io.PrintStream(java.io.FileOutputStream(java.io.FileDescriptor.out), true)
val errListener = org.gradle.api.logging.StandardOutputListener { m ->
    val s = m.toString()
    if (s.contains("e: ") || s.contains("error:")) rawOut.println("::error::" + s.replace("\n", " | ").take(700))
}
tasks.configureEach {
    logging.addStandardErrorListener(errListener)
    logging.addStandardOutputListener(errListener)
}
gradle.buildFinished {
    failure?.let { f ->
        val msg = generateSequence<Throwable>(f) { it.cause }.mapNotNull { it.message }.joinToString(" <- ")
        rawOut.println("::error::BUILD FAILED: " + msg.replace("\n", " | ").take(1800))
    }
}
