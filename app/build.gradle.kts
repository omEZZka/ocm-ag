plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

val appVersionName = (findProperty("appVersionName") as String?) ?: "1.0.0"
val appVersionCode = ((findProperty("appVersionCode") as String?) ?: "1000").toInt()

// ocm-ag is signed with one fixed key for its whole lifetime: every release must install over
// the previous one. There is deliberately no throwaway fallback - a build without the key fails.
val ksFile = rootProject.file("keystore/ocmag-release.jks")
val ksPass = System.getenv("KEYSTORE_PASSWORD") ?: ""
val ksAlias = System.getenv("KEYSTORE_ALIAS") ?: "ocmag"
val signingReady = ksFile.isFile && ksPass.isNotEmpty()

android {
    namespace = "app.opencodemob"
    compileSdk = 35
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "app.ocmag"
        minSdk = 30
        targetSdk = 34
        versionCode = appVersionCode
        versionName = appVersionName
        ndk { abiFilters.add("arm64-v8a") }
        buildConfigField("String", "GITHUB_REPO", "\"omEZZka/ocm-ag\"")
        buildConfigField("String", "AGY_VERSION", "\"1.5.18\"")
        buildConfigField("String", "GOOGLE_WEB_CLIENT_ID", "\"${System.getenv("GOOGLE_WEB_CLIENT_ID") ?: ""}\"")
    }

    signingConfigs {
        create("release") {
            if (signingReady) {
                storeFile = ksFile
                storePassword = ksPass
                keyAlias = ksAlias
                keyPassword = ksPass
            }
        }
    }
    buildTypes {
        release {
            if (signingReady) signingConfig = signingConfigs.getByName("release")
            isMinifyEnabled = false
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures { buildConfig = true }
    androidResources { noCompress += listOf("xz") }
    // proot and its loader ship as native libs: this is the only way to exec them on Android 10+
    packaging { jniLibs { useLegacyPackaging = true } }
}

gradle.taskGraph.whenReady {
    val wantsRelease = allTasks.any { it.name.contains("Release", ignoreCase = true) }
    if (wantsRelease && !signingReady) {
        throw GradleException(
            "Release build needs the ocm-ag signing key: put it at keystore/ocmag-release.jks " +
                "and export KEYSTORE_PASSWORD (alias: ${ksAlias}). " +
                "ocm-ag never generates a throwaway key, so every APK shares one signature."
        )
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.activity:activity-ktx:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.webkit:webkit:1.12.1")
    implementation("androidx.credentials:credentials:1.3.0")
    implementation("androidx.credentials:credentials-play-services-auth:1.3.0")
    implementation("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.10")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("androidx.work:work-runtime-ktx:2.9.1")
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("com.google.mlkit:text-recognition:16.0.1")
}
