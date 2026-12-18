plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.serialization")
}

// Native cores are per-ABI and huge, so they live under src/native/<abi>.
// The default "universal" APK packages both arm64-v8a and armeabi-v7a cores
// and NativeAbi picks the matching set at runtime, so one download works on
// both 64-bit and 32-bit-only phones. Per-ABI APKs remain available via
// -Pabi=arm64-v8a or -Pabi=armeabi-v7a for smaller builds.
val targetAbi: String = (findProperty("abi") as String?) ?: "universal"
val isUniversalAbi = targetAbi == "universal"
val packagedNativeDirs: List<String> = if (isUniversalAbi) {
    listOf("src/native/arm64-v8a", "src/native/armeabi-v7a")
} else {
    listOf("src/native/$targetAbi")
}
require(targetAbi == "universal" || targetAbi == "arm64-v8a" || targetAbi == "armeabi-v7a") {
    "Unsupported -Pabi=$targetAbi (use universal, arm64-v8a or armeabi-v7a)"
}
val packagedAbiFilters: List<String> = if (isUniversalAbi) {
    listOf("arm64-v8a", "armeabi-v7a")
} else {
    listOf(targetAbi)
}

android {
    namespace = "com.haio.bypass"
    compileSdk = 34

    useLibrary("org.apache.http.legacy")

    defaultConfig {
        applicationId = "com.haio.bypass"
        minSdk = 24
        targetSdk = 34
        versionCode = 22
        versionName = "4.0.9"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += packagedAbiFilters
        }
        buildConfigField("String", "NATIVE_ABI", "\"$targetAbi\"")

        buildConfigField(
            "String",
            "HAIO_PORTAL_BASE_URL",
            "\"https://portal.haio.ir/api/v1/\""
        )
    }

    sourceSets {
        getByName("main") {
            // Universal packages both ARM core sets under their ABI-suffixed
            // asset names; per-ABI builds package only the selected directory.
            assets.srcDirs(packagedNativeDirs)
        }
    }

    signingConfigs {
        create("release") {
            storeFile = file("../haio-release.keystore")
            storePassword = System.getenv("KEYSTORE_PASS") ?: "haio2025secure"
            keyAlias = System.getenv("KEY_ALIAS") ?: "haio-release"
            keyPassword = System.getenv("KEY_PASS") ?: "haio2025secure"
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
        // java.time is used by account/portal code and needs backporting below API 26.
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "11"
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    composeOptions {
        kotlinCompilerExtensionVersion = "1.5.8"
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.0.4")

    implementation(libs.core.ktx)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.compose.ui)
    implementation(libs.compose.ui.graphics)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.compose.icons)
    implementation(libs.navigation.compose)

    implementation(libs.okhttp)
    implementation(libs.okhttp.logging)
    implementation(libs.retrofit)
    implementation(libs.retrofit.gson)
    implementation(libs.kotlinx.coroutines)
    implementation(libs.kotlinx.serialization)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.security.crypto)
    // Local QR generation for the single-use HaioGate invite links (no network).
    implementation("com.google.zxing:core:3.5.3")
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")
    implementation("com.google.android.material:material:1.11.0")
    // implementation("com.github.cafebazaar.Poolakey:poolakey:2.2.0")

    testImplementation(libs.junit)
    testImplementation(libs.okhttp.mockwebserver)

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}
