plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// MVP scope: debug APK + unit tests. A release build needs the owner's key.
if (gradle.startParameter.taskNames.any { it.lowercase().contains("release") }) {
    throw GradleException(
        "Synapse is an MVP: release builds and the signing key are handled outside " +
            "this repository. Build debug and unit tests only."
    )
}

android {
    namespace = "com.corejbh.synapse"
    compileSdk = 36
    ndkVersion = "30.0.16248370"

    defaultConfig {
        applicationId = "com.corejbh.synapse"
        minSdk = 26
        targetSdk = 36
        versionCode = 24
        versionName = "0.7.1-teacher"

        // arm64 only, since the on-device teacher engine arrived.
        //
        // `libsynapse_llama.so` carries llama.cpp + ggml; building it for four
        // ABIs quadruples the native build and adds ~10 MB per ABI to the APK,
        // for three ABIs no 0.5B model can be any use on:
        //   * armeabi-v7a is a 32-bit address space — a 400 MB model plus a 2K
        //     context does not fit next to the app;
        //   * x86/x86_64 exist for an emulator, and this app is run on a phone.
        // Coradian (the app this engine comes from) ships arm64-v8a only for the
        // same reason. The CMake project still builds every ABI if an
        // `abiFilters` line is removed here — nothing in the C++ is arm64-only.
        ndk {
            abiFilters += "arm64-v8a"
        }

        externalNativeBuild {
            cmake {
                arguments += listOf("-DANDROID_STL=c++_static")
                cppFlags += listOf("-std=c++17", "-O2", "-ffp-contract=off")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // One fixed debug key for every build, local or CI.
    // app/debug.keystore is a throwaway non-production key committed on purpose, so
    // a new APK always installs over an older one (no INSTALL_FAILED_UPDATE_INCOMPATIBLE)
    // instead of each machine/runner inventing its own ephemeral ~/.android/debug.keystore.
    // SHA-256: 5C:37:85:17:C8:FC:BE:32:88:09:E0:66:F0:EC:75:DF:EA:A7:CF:68:33:72:EC:29:9C:5B:15:C2:3C:E8:44:9C
    signingConfigs {
        getByName("debug") {
            storeFile = file("debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
        }
    }

    buildTypes {
        getByName("debug") {
            isMinifyEnabled = false
            signingConfig = signingConfigs.getByName("debug")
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
        // BuildConfig.VERSION_NAME / VERSION_CODE are written into every log.
        buildConfig = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = false
    }

    packaging {
        jniLibs {
            // The engine .so is loaded straight out of the APK, not extracted to
            // internal storage: a page of the library is never copied, which is
            // what keeps `libsynapse_llama.so` cheap to start.
            useLegacyPackaging = false
        }
        resources {
            excludes += setOf(
                "META-INF/AL2.0",
                "META-INF/LGPL2.1",
                "META-INF/LICENSE.md",
                "META-INF/LICENSE-notice.md"
            )
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.12.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.ui:ui-tooling-preview")
    debugImplementation("androidx.compose.ui:ui-tooling")

    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    testImplementation("junit:junit:4.13.2")
}
