import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Signing secrets live in local.properties (gitignored), same pattern as card-total.
val localProps = Properties().apply {
    val file = rootProject.file("local.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
fun prop(key: String): String? =
    localProps.getProperty(key)?.takeIf { it.isNotBlank() && !it.startsWith("__") }

android {
    namespace = "com.nacly.handset"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.nacly.dctbubble"
        minSdk = 28
        targetSdk = 36
        versionCode = 33
        versionName = "0.21.0"
        ndk {
            // The phone is arm64; keep the APK from carrying three copies of
            // libonnxruntime.so.
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        val ksPath = prop("DCTBUBBLE_STORE_FILE")
        val storePass = prop("DCTBUBBLE_STORE_PASSWORD")
        val alias = prop("DCTBUBBLE_KEY_ALIAS")
        val keyPass = prop("DCTBUBBLE_KEY_PASSWORD")
        if (ksPath != null && storePass != null && alias != null && keyPass != null) {
            create("release") {
                storeFile = file(ksPath)
                storePassword = storePass
                keyAlias = alias
                keyPassword = keyPass
            }
        }
    }

    buildTypes {
        release {
            // Keep Log calls: they are the only diagnostics on the device.
            isMinifyEnabled = false
            signingConfig = signingConfigs.findByName("release")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { compose = true }
    androidResources {
        // vocab.txt and prompt ids are read through AssetManager.
        noCompress += listOf("onnx", "txt", "json")
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.00")
    implementation(composeBom)
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.microsoft.onnxruntime:onnxruntime-android:1.20.0")
    debugImplementation("androidx.compose.ui:ui-tooling")

    // Plain JVM tests: the protocol codec has no Android dependency.
    testImplementation("junit:junit:4.13.2")
}
