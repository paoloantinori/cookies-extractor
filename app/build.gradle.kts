import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// Release signing lives OUTSIDE the repository (COK-22): credentials are read from
// <user.home>/.cookies-extractor/keystore.properties (store.file absolute path,
// store.password, key.alias, key.password). Debug builds and the test suite never
// touch it; release builds fail loudly when the file is missing or incomplete, so no
// unsigned artifact can silently ship (COK-22 review).
val keystorePropertiesFile = file(System.getProperty("user.home") + "/.cookies-extractor/keystore.properties")
val releaseKeystore = Properties().apply {
    if (keystorePropertiesFile.exists()) keystorePropertiesFile.inputStream().use { load(it) }
}
val hasReleaseCredentials = !releaseKeystore.isEmpty() &&
    listOf("store.file", "store.password", "key.alias", "key.password")
        .all { !releaseKeystore.getProperty(it).isNullOrBlank() }

// F-Droid's build server compiles release builds unsigned by design. Its recipe's
// prebuild creates this marker (see metadata in the fdroiddata fork) as the explicit,
// in-source opt-in that lets an unsigned release build succeed there. Locally the
// marker never exists, so the validator below keeps failing unsigned release builds.
val allowUnsignedRelease = file("fdroid-unsigned-marker").exists()

// Fails loudly when the file exists but a key is missing or blank.
fun releaseCredential(key: String): String =
    releaseKeystore.getProperty(key)?.takeIf { it.isNotBlank() }
        ?: error("$keystorePropertiesFile is missing or has a blank '$key'")

android {
    namespace = "com.cookiesextractor.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.cookiesextractor.app"
        minSdk = 24
        targetSdk = 36
        versionCode = 5
        versionName = "1.3.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        if (hasReleaseCredentials) {
            create("release") {
                // a relative store.file resolves against the properties file's directory
                storeFile = keystorePropertiesFile.parentFile.resolve(releaseCredential("store.file"))
                storePassword = releaseCredential("store.password")
                keyAlias = releaseCredential("key.alias")
                keyPassword = releaseCredential("key.password")
            }
        }
    }

    buildTypes {
        debug {
            // COK-48.1 spike: distinct applicationId so the debug build installs on the
            // phone alongside the release-signed app without a signature clash or any
            // data wipe of the real installation.
            applicationIdSuffix = ".spike"
            // COK-54: a distinct launcher label too, so the two icons are
            // tellable apart in the launcher (same icon shape otherwise).
            resValue("string", "app_name", "Cookie Extractor prova")
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (hasReleaseCredentials) signingConfig = signingConfigs.getByName("release")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_21
        targetCompatibility = JavaVersion.VERSION_21
    }

    // Release builds must never ship unsigned (COK-22 review): a validator task that
    // only release build tasks depend on fails at execution time with the recovery
    // hint, while every other invocation (help, assembleDebug, tests) stays green.
    val validateReleaseCredentials = tasks.register("validateReleaseCredentials") {
        doLast {
            check(hasReleaseCredentials || allowUnsignedRelease) {
                "release build requires $keystorePropertiesFile (absolute store.file, " +
                    "store.password, key.alias, key.password); see README, Release signing"
            }
        }
    }
    tasks.matching { it.name in setOf("assembleRelease", "bundleRelease") }.configureEach {
        dependsOn(validateReleaseCredentials)
    }

    kotlinOptions {
        jvmTarget = "21"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")

    testImplementation("junit:junit:4.13.2")
    // the real org.json on the test classpath shadows the android.jar stub, so
    // MonitorAlerts' JSON parsing is unit-testable (COK-26)
    testImplementation("org.json:json:20240303")

    // COK-48.1 spike (debug builds only): same-device ADB client. Served ONLY
    // from mavenLocal (settings.gradle.kts scopes it exclusively to this group):
    // the COK-48.7 instrumented build of the osservatorionessuno/libadb-android-bc
    // fork, publishToMavenLocal'd from ~/data/repo/personal/libadb-android-bc
    // (3.5.3: same sources rebuilt from the published 3.5.1 sources jar plus the
    // COK-49 additive peer-certificate API).
    // No remote repository carries these coordinates; a machine without the local
    // artifact fails resolution by design. Pure-Java SPAKE2 (no LGPL native lib),
    // BouncyCastle lightweight TLS (no Conscrypt, no hidden APIs), bounded read
    // queue with deferred OKAY backpressure and the negotiated-checksum fix that
    // the stock 3.1.1 lacks (it loses/closes localabstract streams after the
    // second write; evidence in
    // .audit/chrome-local-adb/research_libadb-localabstract-ws_2026-11-07.md).
    // Dual GPL-3.0-or-later OR Apache-2.0: used under Apache-2.0.
    debugImplementation("io.github.muntashirakon:libadb:3.5.4")
    debugImplementation("org.bouncycastle:bcpkix-jdk15to18:1.84")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
}
