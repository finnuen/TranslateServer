import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

val appVersion = rootProject.file("version.txt").readText().trim()

// 1.0 -> 10000, 1.2 -> 10200, 1.2.3 -> 10203.
val versionCodeOf = appVersion.split('.').let { parts ->
    val major = parts.getOrNull(0)?.toIntOrNull() ?: 0
    val minor = parts.getOrNull(1)?.toIntOrNull() ?: 0
    val patch = parts.getOrNull(2)?.toIntOrNull() ?: 0
    major * 10_000 + minor * 100 + patch
}

// Release signing is read from keystore.properties, which is gitignored and
// never committed. Without it the release build is refused rather than
// producing an unsigned APK; build.ps1 falls back to a debug-signed test APK.
val keyProps = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists()) file.inputStream().use { load(it) }
}
val releaseStore = keyProps.getProperty("storeFile")?.let { rootProject.file(it) }
val releaseAlias = keyProps.getProperty("keyAlias")
val releaseStorePassword = keyProps.getProperty("storePassword")
val releaseKeyPassword = keyProps.getProperty("keyPassword")
val releaseReady = releaseStore != null && releaseStore.exists() &&
    !releaseAlias.isNullOrBlank() && !releaseStorePassword.isNullOrBlank() && !releaseKeyPassword.isNullOrBlank()

android {
    namespace = "lemon.translateserver"
    compileSdk = 36

    defaultConfig {
        applicationId = "lemon.translateserver"
        minSdk = 26
        targetSdk = 36
        versionCode = versionCodeOf
        versionName = appVersion
        buildConfigField("String", "APP_VERSION", "\"$appVersion\"")
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
    }

    signingConfigs {
        if (releaseReady) {
            create("release") {
                storeFile = releaseStore
                storePassword = releaseStorePassword
                keyAlias = releaseAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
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

    packaging {
        jniLibs {
            useLegacyPackaging = false
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

// A build that silently leaves the native library out produces an APK that
// installs and then fails on every request. Stop before packaging it.
tasks.configureEach {
    if (name.startsWith("merge") && name.endsWith("JniLibFolders")) {
        doFirst {
            val needed = listOf("arm64-v8a", "x86_64")
            val missing = needed.filter { !file("src/main/jniLibs/$it/libtranslate_jni.so").exists() }
            if (missing.isNotEmpty()) {
                throw GradleException(
                    "Native library missing for ${missing.joinToString()}. " +
                        "Run tools/build-native.ps1 (or build.ps1, which does it for you).",
                )
            }
        }
    }
    if (name == "assembleRelease" || name == "bundleRelease" || name == "packageRelease") {
        doFirst {
            if (!releaseReady) {
                throw GradleException(
                    "Release signing is not configured. Create keystore.properties with " +
                        "storeFile, keyAlias, storePassword and keyPassword, or use build.ps1 " +
                        "for a debug-signed test APK.",
                )
            }
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.09.01")
    implementation(composeBom)

    implementation("androidx.activity:activity-compose:1.11.0")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.9.4")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
