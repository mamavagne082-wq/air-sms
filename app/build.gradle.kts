import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("com.google.gms.google-services")
}

val localProps = Properties().apply {
    val f = rootProject.file("local.properties")
    if (f.exists()) f.inputStream().use { load(it) }
}

fun readTurnConfig(name: String): String {
    val raw = localProps.getProperty(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }
        ?: ""
    return raw.replace("\\", "\\\\").replace("\"", "\\\"")
}

android {
    namespace = "com.airhybrid.app"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.airhybrid.app"
        minSdk = 24
        targetSdk = 34
        versionCode = 392
        versionName = "3.9.2"

        buildConfigField("String", "CLOUDFLARE_TURN_KEY_ID", "\"${readTurnConfig("CLOUDFLARE_TURN_KEY_ID")}\"")
        buildConfigField("String", "CLOUDFLARE_TURN_API_TOKEN", "\"${readTurnConfig("CLOUDFLARE_TURN_API_TOKEN")}\"")

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            val keystorePath = System.getenv("SIGNING_KEYSTORE_PATH")
            val storePass = System.getenv("SIGNING_STORE_PASSWORD")
            val alias = System.getenv("SIGNING_KEY_ALIAS")
            val keyPass = System.getenv("SIGNING_KEY_PASSWORD")

            if (!keystorePath.isNullOrBlank() && file(keystorePath).exists()) {
                storeFile = file(keystorePath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        getByName("release") {
            isMinifyEnabled = true
            isShrinkResources = true
            isDebuggable = false
            val releaseSign = signingConfigs.getByName("release")
            signingConfig = if (releaseSign.storeFile != null) {
                releaseSign
            } else {
                signingConfigs.getByName("debug")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
        getByName("debug") {
            isMinifyEnabled = false
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = false
        }
    }

    packaging {
        resources {
            excludes += setOf(
                "/META-INF/{AL2.0,LGPL2.1}",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "DebugProbesKt.bin"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.7.3")
    // Firebase Cloud Sync + Auth + FCM Wakeup
    implementation(platform("com.google.firebase:firebase-bom:33.7.0"))
    implementation("com.google.firebase:firebase-firestore-ktx")
    implementation("com.google.firebase:firebase-auth-ktx")
    implementation("com.google.firebase:firebase-messaging-ktx")
    // Low-latency WebRTC audio/video + Cloudflare Realtime TURN (per-ABI split keeps APKs <20 MB)
    implementation("io.getstream:stream-webrtc-android:1.3.10")
    // Offline Google Nearby Connections API (P2P_CLUSTER, zero API key required, Kotlin 1.9 compatible)
    implementation("com.google.android.gms:play-services-nearby:19.3.0")
    // Google Play Services Auth for private Google Drive appDataFolder scope
    implementation("com.google.android.gms:play-services-auth:21.2.0")
    // Lightweight pure-Java QR code generator/encoder (offline friend add)
    implementation("com.google.zxing:core:3.5.3")
}
