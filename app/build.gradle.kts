import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing lives outside the repo, from keystore.properties (gitignored) or, in CI, from
// REND_RELEASE_* environment variables:
//   storeFile=/path/to/release.jks  storePassword=...  keyAlias=...  keyPassword=...
// Without either, local release builds fall back to the debug key, which is fine for testing but
// cannot update an install signed with the release key. REND_REQUIRE_RELEASE_KEY=1 (set by the
// release workflow) turns that fallback into a build failure, so a published APK is never debug-signed.
val keystoreProps = Properties().apply {
    val f = rootProject.file("keystore.properties")
    if (f.isFile) f.inputStream().use { load(it) }
    mapOf(
        "storeFile" to "REND_RELEASE_STORE_FILE",
        "storePassword" to "REND_RELEASE_STORE_PASSWORD",
        "keyAlias" to "REND_RELEASE_KEY_ALIAS",
        "keyPassword" to "REND_RELEASE_KEY_PASSWORD",
    ).forEach { (key, env) -> System.getenv(env)?.takeIf { it.isNotEmpty() }?.let { setProperty(key, it) } }
}
val requireReleaseKey = System.getenv("REND_REQUIRE_RELEASE_KEY") == "1"
if (requireReleaseKey && keystoreProps.getProperty("storeFile") == null) {
    throw GradleException("REND_REQUIRE_RELEASE_KEY is set but no release key is configured.")
}

android {
    namespace = "com.projectrend.companion"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.projectrend.companion"
        minSdk = 24
        // Play Protect warns about a sideloaded app whose target is more than two levels below the
        // device's Android version, so keep this current. Android 10 still gets plain-path access to
        // the game's folder: requestLegacyExternalStorage is honored on an Android 10 device whatever
        // the target, and Android 11+ reaches the folder by grant or root either way.
        targetSdk = 35
        versionCode = 4
        versionName = "1.0.3"
    }

    signingConfigs {
        if (keystoreProps.getProperty("storeFile") != null) {
            create("release") {
                storeFile = file(keystoreProps.getProperty("storeFile"))
                storePassword = keystoreProps.getProperty("storePassword")
                keyAlias = keystoreProps.getProperty("keyAlias")
                keyPassword = keystoreProps.getProperty("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"))
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }

    lint {
        abortOnError = false
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
