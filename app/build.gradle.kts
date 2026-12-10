import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.compose.compiler)
}

val signingPropsFile = rootProject.file("signing.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.isFile) {
        signingPropsFile.inputStream().use { load(it) }
    }
}

val envKeystorePath = System.getenv("ASTRA_KEYSTORE_PATH")?.takeIf { it.isNotBlank() }
val envKeystorePassword = System.getenv("ASTRA_KEYSTORE_PASSWORD")?.takeIf { it.isNotBlank() }
val envKeyAlias = System.getenv("ASTRA_KEY_ALIAS")?.takeIf { it.isNotBlank() }
val envKeyPassword = System.getenv("ASTRA_KEY_PASSWORD")?.takeIf { it.isNotBlank() }

val resolvedStorePath = envKeystorePath ?: signingProps.getProperty("storeFile")?.takeIf { it.isNotBlank() }
val resolvedStorePassword = envKeystorePassword ?: signingProps.getProperty("storePassword")?.takeIf { it.isNotBlank() }
val resolvedKeyAlias = envKeyAlias ?: signingProps.getProperty("keyAlias")?.takeIf { it.isNotBlank() }
val resolvedKeyPassword = envKeyPassword ?: signingProps.getProperty("keyPassword")?.takeIf { it.isNotBlank() }

val hasReleaseSigning = resolvedStorePath != null &&
    resolvedStorePassword != null &&
    resolvedKeyAlias != null &&
    resolvedKeyPassword != null

val appVersionCode = providers.gradleProperty("versionCode")
    .map { it.toInt() }
    .getOrElse(301)
val appVersionName = providers.gradleProperty("versionName")
    .getOrElse("0.3.1")

android {
    namespace = "com.astra.player"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.eriz.astraplayer"
        minSdk = 35
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        ndk { abiFilters.add("arm64-v8a") }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                val storePath = resolvedStorePath!!
                storeFile = rootProject.file(storePath).takeIf { it.exists() } ?: file(storePath)
                storePassword = resolvedStorePassword
                keyAlias = resolvedKeyAlias
                keyPassword = resolvedKeyPassword
            }
        }
    }

    buildTypes {
        release {
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlinOptions {
        jvmTarget = "11"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += setOf(
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE",
                "META-INF/LICENSE.txt",
                "META-INF/NOTICE",
                "META-INF/NOTICE.txt",
                "META-INF/BCKEY.DSA",
                "META-INF/BCKEY.SF"
            )
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(project(":astv-core"))
    implementation(platform(libs.spatial.bom))
    implementation(libs.spatial.core)
    implementation(libs.spatial.ui.platform)
    implementation(libs.spatial.ui.foundation)
    implementation(libs.spatial.ui.design)
    implementation(libs.spatial.ui.sense)
    implementation(libs.spatial.ui.tracking)
    implementation(libs.androidx.ui.tooling)
    implementation(libs.androidx.annotation)
    implementation(libs.androidx.appcompat)

    // Media3 ExoPlayer (hardware MediaCodec + optional GL sharpening + software audio decoder)
    implementation(libs.media3.exoplayer)
    implementation(libs.media3.effect)
    implementation(libs.media3.datasource)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.common)

    // Optional local Media3 extension AARs (e.g., self-built LGPLv2.1 media3-decoder-ffmpeg)
    implementation(fileTree(mapOf("dir" to "libs", "include" to listOf("*.aar"))))

    // Optional GPLv3 Jellyfin FFmpeg software audio decoder (disabled by default to keep the
    // default build free of GPLv3 copyleft dependencies; opt in locally via -PenableJellyfinFfmpeg=true)
    val enableJellyfinFfmpeg = providers.gradleProperty("enableJellyfinFfmpeg")
        .map { it.equals("true", ignoreCase = true) }
        .getOrElse(false)
    if (enableJellyfinFfmpeg) {
        implementation(libs.media3.ffmpeg.decoder)
    }

    // NAS Protocols: SMB2/3, WebDAV & DLNA HTTP
    implementation(libs.smbj)
    implementation(libs.okhttp)

    // Subtitle charset detection
    implementation(libs.juniversalchardet)

    // Coroutines, Lifecycle & Encrypted Credentials
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.security.crypto)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation("org.json:json:20240303")
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    debugImplementation(libs.androidx.ui.tooling.preview)
}

configurations.all {
    resolutionStrategy {
        exclude("androidx.compose.ui", "ui")
        exclude("androidx.compose.ui", "ui-graphics")
        exclude("androidx.compose.ui", "ui-text")
        exclude("androidx.compose.foundation", "foundation")
    }
}
