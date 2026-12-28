import java.util.Properties
import java.io.FileInputStream

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.ksp)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.hilt)
    alias(libs.plugins.baselineprofile)
    alias(libs.plugins.roborazzi)
}

val localProperties = Properties()
val localPropertiesFile = rootProject.file("local.properties")
if (localPropertiesFile.exists()) {
    localProperties.load(FileInputStream(localPropertiesFile))
}
val defaultSalt = "\"XGRlBW9FXlekgbPrRHuSiA\""
val rawSalt = localProperties.getProperty("YANDEX_SALT")
    ?: System.getenv("YANDEX_SALT")
val yandexSalt = if (rawSalt.isNullOrBlank()) {
    defaultSalt
} else if (rawSalt.startsWith("\"") && rawSalt.endsWith("\"")) {
    rawSalt
} else {
    "\"$rawSalt\""
}

// Sign-in by a code on the phone (devices without WebView) needs the secret of the client the app signs in as.
// It is never kept in the repository: local.properties or the CI secret. Without it the app explains how to enable WebView.
val deviceSecret = (localProperties.getProperty("YANDEX_DEVICE_SECRET") ?: System.getenv("YANDEX_DEVICE_SECRET")).orEmpty()
    .trim().removeSurrounding("\"")
val androidSignKey = (localProperties.getProperty("YANDEX_ANDROID_SIGN_KEY") ?: System.getenv("YANDEX_ANDROID_SIGN_KEY")).orEmpty()
    .trim().removeSurrounding("\"")
val desktopSignKey = (localProperties.getProperty("YANDEX_DESKTOP_SIGN_KEY") ?: System.getenv("YANDEX_DESKTOP_SIGN_KEY")).orEmpty()
    .trim().removeSurrounding("\"")
val webSignKey = (localProperties.getProperty("YANDEX_WEB_SIGN_KEY") ?: System.getenv("YANDEX_WEB_SIGN_KEY")).orEmpty()
    .trim().removeSurrounding("\"")

composeCompiler {
    stabilityConfigurationFiles.add(rootProject.layout.projectDirectory.file("app/compose-stability.conf"))
    // `-PcomposeReports` writes the compiler's stability and skippability reports to build/compose_reports
    if (project.hasProperty("composeReports")) {
        reportsDestination.set(layout.buildDirectory.dir("compose_reports"))
        metricsDestination.set(layout.buildDirectory.dir("compose_reports"))
    }
}

android {
    namespace = "com.korenskoy.yandexmusic"
    compileSdk {
        version = release(37)
    }

    // Every lint warning fails the build: the code base is kept at zero warnings.
    lint {
        warningsAsErrors = true
        abortOnError = true
        lintConfig = file("lint.xml")
    }

    defaultConfig {
        applicationId = "YandexMusicLite.KorenskoyR"
        minSdk = 25
        targetSdk = 36
        versionCode = 75
        buildConfigField("boolean", "QA_TRACE", (providers.gradleProperty("qaTrace").orNull == "true").toString())
        versionName = "1.17.8"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        buildConfigField("String", "YANDEX_SALT", yandexSalt)
        buildConfigField("String", "YANDEX_DEVICE_SECRET", "\"$deviceSecret\"")
        buildConfigField("String", "YANDEX_ANDROID_SIGN_KEY", "\"$androidSignKey\"")
        buildConfigField("String", "YANDEX_DESKTOP_SIGN_KEY", "\"$desktopSignKey\"")
        buildConfigField("String", "YANDEX_WEB_SIGN_KEY", "\"$webSignKey\"")

        ndk {
            abiFilters.addAll(listOf("armeabi-v7a", "arm64-v8a", "x86", "x86_64"))
        }
    }

    val keystorePath = localProperties.getProperty("KEYSTORE_FILE") ?: System.getenv("KEYSTORE_FILE") ?: "release.keystore"
    val releaseKeystore = rootProject.file(keystorePath)
    val keystorePassword = localProperties.getProperty("KEYSTORE_PASSWORD") ?: System.getenv("KEYSTORE_PASSWORD") ?: ""
    val keyAlias = localProperties.getProperty("KEY_ALIAS") ?: System.getenv("KEY_ALIAS") ?: ""
    val keyPassword = localProperties.getProperty("KEY_PASSWORD") ?: System.getenv("KEY_PASSWORD") ?: ""

    val hasValidSigning = releaseKeystore.exists() &&
        keystorePassword.isNotEmpty() &&
        keyAlias.isNotEmpty() &&
        keyPassword.isNotEmpty()

    signingConfigs {
        create("release") {
            if (hasValidSigning) {
                storeFile = releaseKeystore
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            // Only a requested release build needs the production keystore; tests and lint run without it (CI)
            val releaseRequested = gradle.startParameter.taskNames.any {
                it.contains("Release", ignoreCase = true) && !it.contains("UnitTest", ignoreCase = true)
            }
            if (!hasValidSigning && releaseRequested) {
                throw GradleException("Cannot build release APK without production keystore! Missing valid release.keystore or signing credentials.")
            }
            signingConfig = if (hasValidSigning) signingConfigs.getByName("release") else null
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
        debug {
            signingConfig = if (hasValidSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }
    androidResources {
        noCompress.add("mp3")
    }
    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
        resources {
            excludes += listOf("DebugProbesKt.bin")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    testOptions {
        // Robolectric screenshot tests render with the app's real resources
        unitTests.isIncludeAndroidResources = true
        // The layout audit runs on the Android versions it is given: -PauditSdks=28,30,33,35,36 before a release (9,
        // 11, 13, 15, 16); Android 15 alone otherwise, so CI stays quick. Applied only to the 5-SDK LayoutAudit matrix
        // via AuditSdkPicker so targeted @Config(sdk = [27/28/33]) regression tests are never silenced.
        unitTests.all {
            it.systemProperty("auditSdks", providers.gradleProperty("auditSdks").getOrElse("35"))
            // The report of «В авто»'s button sizes in millimetres (CarSizeReport), only when asked: -PcarSizeReport
            it.systemProperty("carSizeReport", providers.gradleProperty("carSizeReport").map { "true" }.getOrElse("false"))
            // Android 16's runtime reaches into the JDK's file descriptors: allowed, or every test on it fails at setup
            it.jvmArgs("--add-exports=java.base/jdk.internal.access=ALL-UNNAMED")
            val forks = providers.gradleProperty("testForks").map { it.toInt() }.getOrElse(1)
            if (forks > 1) it.maxParallelForks = forks
            // A single worker still loads every Robolectric runtime in a multi-SDK audit.
            if (forks > 1 || providers.gradleProperty("auditSdks").orNull?.contains(',') == true) {
                it.maxHeapSize = "2048m"
            }
        }
    }
}

// Reference screenshots live in git: ./gradlew recordRoborazziDebug to update, verifyRoborazziDebug to compare
roborazzi {
    outputDir.set(file("src/test/screenshots"))
}

// Room schemas are versioned in git, so each future migration can be checked against the previous schema
ksp {
    arg("room.schemaLocation", "$projectDir/schemas")
}

dependencies {
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.androidx.compose.material.icons.extended)

    // Hilt
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.androidx.hilt.navigation.compose)
    implementation(libs.androidx.hilt.lifecycle.viewmodel.compose)

    // Retrofit & OkHttp
    implementation(libs.retrofit)
    implementation(libs.retrofit.kotlinx.serialization)
    implementation(libs.okhttp.logging)
    implementation(libs.zxing.core)

    // Media3
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.session)
    implementation(libs.media3.exoplayer.hls)

    // Coroutines & Serialization
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    // Security & Navigation & Image Loading
    implementation(libs.androidx.security.crypto)
    implementation(libs.androidx.navigation.compose)
    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.palette.ktx)
    // Installs the bundled Baseline Profile on devices without Play Store (sideloaded APK)
    implementation(libs.androidx.profileinstaller)
    implementation(libs.androidx.core.splashscreen)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(libs.androidx.glance.appwidget)
    implementation(libs.androidx.room.runtime)
    implementation(libs.androidx.room.ktx)
    ksp(libs.androidx.room.compiler)
    baselineProfile(project(":baselineprofile"))

    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    testImplementation(libs.junit)
    testImplementation(platform(libs.androidx.compose.bom))
    testImplementation(libs.androidx.compose.ui.test.junit4)
    testImplementation(libs.robolectric)
    testImplementation(libs.roborazzi)
    testImplementation(libs.roborazzi.compose)
    testImplementation(libs.roborazzi.junit.rule)
    testImplementation(libs.androidx.glance.appwidget.testing)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.uiautomator)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
    debugImplementation(libs.androidx.compose.ui.tooling)
}
