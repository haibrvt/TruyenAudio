import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

android {
    namespace = "com.personal.truyenaudio"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.personal.truyenaudio"
        minSdk = 24
        targetSdk = 34
        versionCode = 18
        versionName = "2.3.6"
        buildConfigField("String", "GITHUB_REPO", "\"haibrvt/TruyenAudio\"")
        buildConfigField("String", "VIP_LOGIN", "\"${localProps.getProperty("vip.login", "")}\"")
        buildConfigField("String", "VIP_PASSWORD", "\"${localProps.getProperty("vip.password", "")}\"")
        buildConfigField("String", "TELEMETRY_URL", "\"${localProps.getProperty("telemetry.url", "")}\"")
    }

    signingConfigs {
        getByName("debug") {
            val ciKeystore = rootProject.file("ci-debug.keystore")
            if (ciKeystore.exists()) {
                storeFile = ciKeystore
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".rebuilt"
            versionNameSuffix = "-rebuilt"
        }
        release {
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.1.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.swiperefreshlayout:swiperefreshlayout:1.1.0")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.activity:activity-ktx:1.8.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.7.0")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")

    // Media3 playback & MediaSessionService
    implementation("androidx.media3:media3-exoplayer:1.4.1")
    implementation("androidx.media3:media3-session:1.4.1")
    implementation("androidx.media3:media3-ui:1.4.1")

    // Networking, HTML parsing, image loading & coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jsoup:jsoup:1.17.2")
    implementation("io.coil-kt:coil:2.6.0")

    // YouTube Audio extraction (no API key)
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs_nio:2.1.4")
    implementation("com.github.teamnewpipe:NewPipeExtractor:v0.26.5")

    // Daily background device heartbeat
    implementation("androidx.work:work-runtime-ktx:2.9.1")
}
