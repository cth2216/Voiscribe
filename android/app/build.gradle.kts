import java.io.File
import java.util.Properties
import org.gradle.kotlin.dsl.support.serviceOf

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

// Native STT engines, pinned by the shared model manifest.
@Suppress("UNCHECKED_CAST")
val engines = (groovy.json.JsonSlurper().parse(file("../../shared/schema/local_models.v1.json"))
    as Map<String, Any>)["engines"] as Map<String, Map<String, String>>
val tinyasrCommit = engines.getValue("tinyasr").getValue("commit")
val whisperCommit = engines.getValue("whisper").getValue("commit")

val tinyasrDir = layout.buildDirectory.dir("tinyasr/$tinyasrCommit").get().asFile
val tinyasrLib = File(tinyasrDir, "target/aarch64-linux-android/release/libtinyasr.a")

val fetchTinyasr = tasks.register("fetchTinyasr") {
    val source = tinyasrDir
    val url = engines.getValue("tinyasr").getValue("sourceUrl")
    val commit = tinyasrCommit
    val exec = serviceOf<ExecOperations>()
    onlyIf { !File(source, "Cargo.toml").isFile }
    doLast {
        source.mkdirs()
        fun git(vararg args: String) = exec.exec {
            workingDir = source
            commandLine(listOf("git") + args)
        }
        git("init", "-q")
        git("remote", "add", "origin", url)
        git("fetch", "-q", "--depth", "1", "--filter=blob:none", "origin", commit)
        // Skip the repository's ~1 GB of bundled models.
        git("sparse-checkout", "set", "--no-cone", "/*", "!/models/", "!/web/")
        git("checkout", "-q", "FETCH_HEAD")
    }
}

val buildTinyasr = tasks.register<Exec>("buildTinyasr") {
    dependsOn(fetchTinyasr)
    workingDir = tinyasrDir
    commandLine("cargo", "build", "--release", "--target", "aarch64-linux-android", "--features", "c-api", "--lib")
    environment("CARGO_TARGET_DIR", File(tinyasrDir, "target").absolutePath)
    // Cargo does its own up-to-date check.
}

tasks.configureEach {
    if (name.startsWith("configureCMake") || name.startsWith("buildCMake")) dependsOn(buildTinyasr)
}

android {
    namespace = "com.cth2216.voiscribe"
    compileSdk = 35
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.cth2216.voiscribe"
        minSdk = 26
        targetSdk = 35
        versionCode = 3
        versionName = "2.0.1"
        base.archivesName.set("Voiscribe-$versionName")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"

        ndk { abiFilters += "arm64-v8a" }
        externalNativeBuild {
            cmake {
                arguments += listOf(
                    // Debug APKs too: unoptimised ggml is unusably slow.
                    "-DCMAKE_BUILD_TYPE=Release",
                    "-DWHISPER_COMMIT=$whisperCommit",
                    "-DTINYASR_INCLUDE_DIR=${File(tinyasrDir, "include").invariantSeparatorsPath}",
                    "-DTINYASR_LIBRARY=${tinyasrLib.invariantSeparatorsPath}",
                )
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.31.6"
            // Short path: the whisper.cpp object tree overflows Windows' 260 characters otherwise.
            buildStagingDirectory = rootProject.file(".cxx")
        }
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
