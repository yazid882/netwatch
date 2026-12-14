plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// AdMob identifiers. Defaults are Google TEST IDs ONLY — safe to click,
// no real revenue, no invalid-click risk. For the real Play release pass
// Farok's own NetWatch IDs (create the app + banner + interstitial units
// in AdMob first), e.g.:
//   gradle assembleRelease -PadmobAppId=ca-app-pub-XXXX~YYYY \
//       -PadmobBannerId=ca-app-pub-XXXX/ZZZZ \
//       -PadmobInterstitialId=ca-app-pub-XXXX/WWWW
// Real IDs must never be committed to source. NEVER click ads in a
// real-ads build: invalid clicks can suspend AdMob.
val admobAppId = (project.findProperty("admobAppId") as String?)
    ?: "ca-app-pub-3940256099942544~3347511713" // Google sample App ID
val admobBannerId = (project.findProperty("admobBannerId") as String?)
    ?: "ca-app-pub-3940256099942544/6300978111" // Google sample banner
val admobInterstitialId = (project.findProperty("admobInterstitialId") as String?)
    ?: "ca-app-pub-3940256099942544/1033173712" // Google sample interstitial
val adsTest = admobAppId.startsWith("ca-app-pub-3940256099942544")

// Optional: sign debug builds with an existing debug keystore (same
// signature across manual/Gradle builds). Set DEBUG_KEYSTORE=/path.
val debugKeystorePath = System.getenv("DEBUG_KEYSTORE")

android {
    namespace = "com.yazid882.netwatch"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.yazid882.netwatch"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0.0"

        manifestPlaceholders["admobAppId"] = admobAppId
        buildConfigField("String", "ADMOB_APP_ID", "\"$admobAppId\"")
        buildConfigField("String", "ADMOB_BANNER_ID", "\"$admobBannerId\"")
        buildConfigField("String", "ADMOB_INTERSTITIAL_ID", "\"$admobInterstitialId\"")
        buildConfigField("boolean", "ADS_TEST", adsTest.toString())
    }

    signingConfigs {
        if (!debugKeystorePath.isNullOrBlank()) {
            getByName("debug") {
                storeFile = file(debugKeystorePath)
                storePassword = "android"
                keyAlias = "androiddebugkey"
                keyPassword = "android"
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    buildFeatures {
        buildConfig = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    // Google Mobile Ads SDK (AdMob banner + interstitial). The WebView
    // serves bundled assets itself (no AndroidX WebViewAssetLoader), and
    // there is deliberately NO foreground service / boot receiver:
    // monitoring runs only while the Activity is alive.
    // NOTE: Play Billing is deliberately deferred to the Play release to
    // reduce launch risk; the premium setting already gates ads, billing
    // will set it later.
    implementation("com.google.android.gms:play-services-ads:25.5.0")
}
