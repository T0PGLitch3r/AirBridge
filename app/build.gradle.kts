plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.t0pglitch3r.airbridge"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.t0pglitch3r.airbridge"
        minSdk = 29
        targetSdk = 34
        // every GitHub build gets a higher number, so Android installs it as an update
        val build = (System.getenv("GITHUB_RUN_NUMBER") ?: "1").toInt()
        versionCode = build
        versionName = "0.1.$build-alpha"
    }

    // One permanent key: updates install over the old app (no uninstall, settings and PS5 password kept).
    // The key comes from the repo secrets KEYSTORE_B64 / KEYSTORE_PASS (decoded by the workflow).
    val releaseStore = file("airbridge-release.jks")
    signingConfigs {
        create("airbridge") {
            if (releaseStore.exists()) {
                storeFile = releaseStore
                storePassword = System.getenv("KEYSTORE_PASS")
                keyAlias = "airbridge"
                keyPassword = System.getenv("KEYSTORE_PASS")
            }
        }
    }
    buildTypes {
        release {
            isMinifyEnabled = false
            signingConfig = if (releaseStore.exists()) signingConfigs.getByName("airbridge") else signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { viewBinding = false }
    packaging {
        resources.excludes += setOf("META-INF/versions/9/OSGI-INF/MANIFEST.MF", "META-INF/*.kotlin_module")
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // Crypto for Apple pairing: SRP-6a, Ed25519, X25519, ChaCha20-Poly1305, HKDF
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    // Binary / XML property lists used by the AirPlay HTTP API
    implementation("com.googlecode.plist:dd-plist:1.28")
}
