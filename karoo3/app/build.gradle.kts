plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.homewind.karoo"
    compileSdk = 34

    defaultConfig {
        applicationId = "io.homewind.karoo"
        minSdk = 31 // Karoo 3: Android 12
        // 28 on purpose: only apps targeting Android 9 or lower may turn Wi-Fi on themselves
        // (WifiManager.setWifiEnabled). The Karoo turns Wi-Fi off at ride start; a tap on a
        // "Wi-Fi off" field turns it back on without the system panel. Sideloaded only, so the
        // Play Store's target level rule does not apply.
        targetSdk = 28
        // versionCode = (major * 10000 + minor * 100 + patch) * 100 (CI checks it); the last two
        // digits are free for betas. The Karoo compares it with latestVersionCode in manifest.json
        // to offer updates. (Up to 1.6.2 the code had no "* 100"; 1.6.2 = 10602.)
        versionCode = 1100000
        versionName = "1.10.0"
        // Beta builds (karoo3.yml, manual run with beta=true) override both: name "<version>-beta.<run>",
        // code = release − 100 + n (n-th beta of this version, 1..99): every beta installs over the
        // one before, and the release of this version installs over all of them.
        System.getenv("KAROO_BETA_NAME")?.takeIf { it.isNotBlank() }?.let { versionName = it }
        System.getenv("KAROO_BETA_CODE")?.toIntOrNull()?.let { versionCode = it }
        // Update channel the Karoo checks (AndroidManifest MANIFEST_URL): beta builds get their own.
        manifestPlaceholders["manifestUrl"] =
            if (System.getenv("KAROO_BETA_NAME").isNullOrBlank()) {
                "https://github.com/mLihs/Homewind-Bike-Computer/releases/download/karoo3-latest/manifest.json"
            } else {
                "https://github.com/mLihs/Homewind-Bike-Computer/releases/download/karoo3-beta/manifest.json"
            }
    }

    // Release signing from environment (GitHub secrets in CI). Without it the release
    // build stays unsigned and CI ships the debug build instead.
    val keystoreFile = System.getenv("KAROO_KEYSTORE_FILE")?.takeIf { it.isNotBlank() }?.let { file(it) }?.takeIf { it.exists() }
    if (keystoreFile != null) {
        signingConfigs {
            create("homewind") {
                storeFile = keystoreFile
                storePassword = System.getenv("KAROO_KEYSTORE_PASSWORD")
                keyAlias = System.getenv("KAROO_KEY_ALIAS")
                keyPassword = System.getenv("KAROO_KEY_PASSWORD")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (keystoreFile != null) signingConfig = signingConfigs.getByName("homewind")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    sourceSets {
        // Ride control library (libs/ride-control, a copy of mLihs/homewind-ride-controler-lib, see its README).
        getByName("main").java.srcDirs(
            "src/main/kotlin",
            "../libs/ride-control/kotlin/core/src/main/kotlin",
            "../libs/ride-control/kotlin/obc/src/main/kotlin",
            "../libs/ride-control/kotlin/zwift/src/main/kotlin",
            "../libs/ride-control/kotlin/android/src/main/kotlin",
        )
        getByName("test").java.srcDir("src/test/kotlin")
    }

    lint {
        disable += "ExpiredTargetSdkVersion" // see targetSdk above
    }

    buildFeatures {
        buildConfig = true
        compose = true // Glance (RemoteViews for the graphical data fields)
    }
}

dependencies {
    implementation(libs.karoo.ext)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.core.ktx)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.okhttp)
    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
