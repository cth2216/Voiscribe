import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
}

fun loadOptionalReleaseSigning(): Map<String, String>? {
    val envPath = System.getenv("VOISCRIBE_KEYSTORE_PATH")?.trim().orEmpty()
    val envStorePass = System.getenv("VOISCRIBE_KEYSTORE_PASSWORD")?.trim().orEmpty()
    val envAlias = System.getenv("VOISCRIBE_KEY_ALIAS")?.trim().orEmpty()
    val envKeyPass = System.getenv("VOISCRIBE_KEY_PASSWORD")?.trim().orEmpty()
    if (envPath.isNotEmpty() && envStorePass.isNotEmpty() && envAlias.isNotEmpty() && envKeyPass.isNotEmpty()) {
        val f = File(envPath)
        if (f.isFile) {
            return mapOf(
                "storeFile" to f.absolutePath,
                "storePassword" to envStorePass,
                "keyAlias" to envAlias,
                "keyPassword" to envKeyPass,
            )
        }
    }

    val userHome = System.getenv("USERPROFILE")?.takeIf { it.isNotBlank() }
        ?: System.getProperty("user.home").orEmpty()
    if (userHome.isBlank()) return null

    val propFile = File(userHome, ".android/voiscribe-release.properties")
    if (!propFile.isFile) return null

    val props = Properties().apply {
        propFile.inputStream().use { load(it) }
    }
    val storeFile = props.getProperty("storeFile")?.trim().orEmpty()
    val storePassword = props.getProperty("storePassword")?.trim().orEmpty()
    val keyAlias = props.getProperty("keyAlias")?.trim().orEmpty()
    val keyPassword = props.getProperty("keyPassword")?.trim().orEmpty()
    if (storeFile.isEmpty() || storePassword.isEmpty() || keyAlias.isEmpty() || keyPassword.isEmpty()) {
        return null
    }
    val resolvedStore = File(storeFile).let { if (it.isAbsolute) it else File(propFile.parentFile, storeFile) }
    if (!resolvedStore.isFile) return null

    return mapOf(
        "storeFile" to resolvedStore.absolutePath,
        "storePassword" to storePassword,
        "keyAlias" to keyAlias,
        "keyPassword" to keyPassword,
    )
}

val releaseSigningProps = loadOptionalReleaseSigning()

android {
    namespace = "com.cth2216.voiscribe"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.cth2216.voiscribe"
        minSdk = 26
        targetSdk = 35
        versionCode = 1
        versionName = "0.3.0"
        base.archivesName.set("Voiscribe-$versionName")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (releaseSigningProps != null) {
            create("release") {
                storeFile = File(releaseSigningProps.getValue("storeFile"))
                storePassword = releaseSigningProps.getValue("storePassword")
                keyAlias = releaseSigningProps.getValue("keyAlias")
                keyPassword = releaseSigningProps.getValue("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            if (releaseSigningProps != null) {
                signingConfig = signingConfigs.getByName("release")
            }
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

    sourceSets {
        getByName("main") {
            resources.directories.add("../../shared")
        }
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2025.02.00")
    implementation(composeBom)
    androidTestImplementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.activity:activity-compose:1.10.1")

    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    implementation("androidx.datastore:datastore-preferences:1.1.3")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Lightweight QR scanning (CameraX + ZXing core)
    implementation("androidx.camera:camera-core:1.4.1")
    implementation("androidx.camera:camera-camera2:1.4.1")
    implementation("androidx.camera:camera-lifecycle:1.4.1")
    implementation("androidx.camera:camera-view:1.4.1")
    implementation("com.google.zxing:core:3.5.3")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
