import java.time.LocalDate

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.devtools.ksp")
}

// The date shown in About: the date of the commit being built, so the same source always gives the same APK.
// Without git (a source archive) it falls back to today.
val buildDate: String = runCatching {
    providers.exec { commandLine("git", "log", "-1", "--format=%cs") }.standardOutput.asText.get().trim()
}.getOrNull()?.takeIf { Regex("[0-9]{4}-[0-9]{2}-[0-9]{2}").matches(it) } ?: LocalDate.now().toString()

android {
    namespace = "com.arcticfoxapps.peeriche"
    compileSdk = 35
    signingConfigs {
        create("release") {
            val signingPath = System.getenv("PEERICHE_KEYSTORE")
            if (!signingPath.isNullOrBlank()) {
                storeFile = file(signingPath)
                storePassword = System.getenv("PEERICHE_STORE_PASSWORD")
                keyAlias = "peeriche-release"
                keyPassword = System.getenv("PEERICHE_KEY_PASSWORD")
            }
        }
    }
    buildTypes {
        getByName("release") {
            if (!System.getenv("PEERICHE_KEYSTORE").isNullOrBlank()) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
    defaultConfig {
        buildConfigField("String", "BUILD_DATE", "\"$buildDate\"")
        applicationId = "com.arcticfoxapps.peeriche"
        minSdk = 23
        targetSdk = 35
        versionCode = 56
        versionName = "0.9.33"
        testInstrumentationRunner = "com.arcticfoxapps.peeriche.AuthSmokeInstrumentation"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true; buildConfig = true }
    // Speech subtitles: the recognizer is packaged for 64-bit ARM phones only (and x86-64 emulators in debug
    // builds, below), which keeps the APK from growing by four copies of a large native library.
    packaging {
        jniLibs.excludes += listOf("lib/armeabi-v7a/libsherpa-onnx-jni.so", "lib/x86/libsherpa-onnx-jni.so", "lib/x86/libonnxruntime.so")
    }
}

androidComponents {
    onVariants(selector().withBuildType("release")) { variant ->
        variant.packaging.jniLibs.excludes.add("lib/x86_64/libsherpa-onnx-jni.so")
    }
}

dependencies {
    implementation("com.github.pedroSG94.RootEncoder:library:2.5.4")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.compose.ui:ui:1.7.6")
    implementation("androidx.compose.ui:ui-tooling-preview:1.7.6")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.compose.material:material-icons-extended:1.7.6")
    implementation("androidx.navigation:navigation-compose:2.8.5")
    implementation("androidx.media3:media3-exoplayer:1.5.1")
    implementation("androidx.media3:media3-exoplayer-hls:1.5.1")
    implementation("androidx.media3:media3-datasource-okhttp:1.5.1")
    implementation("androidx.media3:media3-ui:1.5.1")
    implementation("androidx.media3:media3-session:1.5.1")
    implementation("com.squareup.retrofit2:retrofit:2.11.0")
    implementation("com.squareup.retrofit2:converter-gson:2.11.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("com.google.mlkit:translate:17.0.3")
    implementation("com.google.mlkit:language-id:17.0.6")
    // Speech recognition for subtitles; fetched by tools/fetch_sherpa_onnx.py, as it is too large for git.
    implementation(files("libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar"))
    implementation("org.apache.commons:commons-compress:1.28.0")
    testImplementation("junit:junit:4.13.2")
    debugImplementation("androidx.compose.ui:ui-tooling:1.7.6")
}
