import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "dev.fastdl.android"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.fastdl.android"
        minSdk = 29 // Android 10: scoped storage everywhere, MediaStore.Downloads
        targetSdk = 35
        versionCode = 5
        versionName = "0.5.0"
        ndk {
            // yt-dlp's Python and ffmpeg are native: phones from the last ~10 years are arm64, older ones armv7.
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true // youtubedl-android runs its Python/ffmpeg from the extracted native-library folder
        }
    }

    splits {
        abi {
            isEnable = true
            reset()
            include("arm64-v8a", "armeabi-v7a")
            isUniversalApk = true
        }
    }

    signingConfigs {
        // Release builds are signed with the key the environment names (CI secrets), else with keystore.properties on
        // this PC (git-ignored, like the key). Never write a password here: this file is public. The same key must
        // sign every release, or phones refuse to install an update over the previous version.
        val local = Properties().apply {
            rootProject.file("keystore.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
        }
        fun key(env: String, name: String): String? = System.getenv(env) ?: local.getProperty(name)
        val keystore = key("FASTDL_KEYSTORE", "storeFile")
        if (keystore != null) {
            create("release") {
                storeFile = rootProject.file(keystore)
                storePassword = key("FASTDL_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = key("FASTDL_KEY_ALIAS", "keyAlias")
                keyPassword = key("FASTDL_KEY_PASSWORD", "keyPassword")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(project(":engine"))
    // yt-dlp (with Python), ffmpeg (joins video + audio) and aria2c (several connections per stream) for Android
    implementation("io.github.junkfood02.youtubedl-android:library:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:ffmpeg:0.18.1")
    implementation("io.github.junkfood02.youtubedl-android:aria2c:0.18.1")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.browser:browser:1.10.0") // Google sign-in in a Chrome tab (Account.kt)
    // Google's own account picker for sign-in (no browser: works where supabase.co is blocked)
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.2.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core") // the small built-in icon set (not the 10 MB extended one)
    implementation("androidx.compose.ui:ui")
}
