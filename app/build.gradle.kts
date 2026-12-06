plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val envKeystorePath: String? = System.getenv("IGRUXA_PSP_KEYSTORE_PATH")
val envKeystorePass: String? = System.getenv("IGRUXA_PSP_KEYSTORE_PASS")
val envKeyAlias: String? = System.getenv("IGRUXA_PSP_KEY_ALIAS")
val envKeyPass: String? = System.getenv("IGRUXA_PSP_KEY_PASS")

val defaultProjectKeystore = file("igruxa_psp_release.keystore")
val resolvedKeystoreFile = when {
    !envKeystorePath.isNullOrBlank() && file(envKeystorePath).exists() -> file(envKeystorePath)
    defaultProjectKeystore.exists() -> defaultProjectKeystore
    else -> null
}
val resolvedStorePass = envKeystorePass?.takeIf { it.isNotBlank() } ?: "igruxa-psp-release-key"
val resolvedKeyAlias = envKeyAlias?.takeIf { it.isNotBlank() } ?: "igruxapsp"
val resolvedKeyPass = envKeyPass?.takeIf { it.isNotBlank() } ?: resolvedStorePass
val hasReleaseSigning = resolvedKeystoreFile != null

val propVersionCode: Int = (findProperty("versionCode") as? String)?.toIntOrNull() ?: 1
val propVersionName: String = (findProperty("versionName") as? String)?.takeIf { it.isNotBlank() } ?: "1.0.0"

android {
    namespace = "com.garickbox.igruxapsp"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.garickbox.igruxapsp"
        minSdk = 23
        targetSdk = 34
        versionCode = propVersionCode
        versionName = propVersionName

        ndk {
            abiFilters += listOf("arm64-v8a", "armeabi-v7a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = resolvedKeystoreFile!!
                storePassword = resolvedStorePass
                keyAlias = resolvedKeyAlias
                keyPassword = resolvedKeyPass
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            isShrinkResources = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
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

    packaging {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    lint {
        abortOnError = false
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.github.Swordfish90:LibretroDroid:0.13.2")
}
