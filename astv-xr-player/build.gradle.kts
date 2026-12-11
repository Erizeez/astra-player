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
    .getOrElse(302)
val appVersionName = providers.gradleProperty("versionName")
    .getOrElse("0.3.2")

android {
    namespace = "com.astra.xrplayer"
    compileSdk = 35
    ndkVersion = "27.2.12479018"

    defaultConfig {
        applicationId = "com.eriz.astraplayer.xr"
        minSdk = 35
        targetSdk = 35
        versionCode = appVersionCode
        versionName = appVersionName

        ndk {
            abiFilters.add("arm64-v8a")
        }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-Wall", "-Wextra", "-Wno-unused-parameter")
                arguments += listOf("-DANDROID_STL=c++_shared")
            }
        }
    }

    buildFeatures {
        prefab = true
        compose = true
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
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

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
        }
    }

    lint {
        abortOnError = true
        checkOnly += setOf("NewApi", "InlinedApi", "WrongThread")
    }
}

dependencies {
    implementation(project(":astv-core"))
    implementation(libs.openxr.loader)
    implementation(libs.androidx.core.ktx)

    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.activity:activity-compose:1.10.1")

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
