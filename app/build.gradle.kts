import java.io.File
import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.cinemacam.benchmark"
    compileSdk = 35
    buildToolsVersion = "35.0.0"

    defaultConfig {
        applicationId = "com.cinemacam.benchmark"
        minSdk = 30
        targetSdk = 35
        versionCode = 1
        versionName = "0.2.0"

        ndk {
            abiFilters += listOf("arm64-v8a")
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
        debug {
            isDebuggable = true
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    buildFeatures {
        compose = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

val buildRustJni by tasks.registering(Exec::class) {
    group = "build"
    description = "Builds Rust libcinemacam_core.so for arm64-v8a via cargo-ndk"
    workingDir = rootProject.file("rust")

    val jniLibsDir = project.file("src/main/jniLibs")
    val localProps = Properties().apply {
        val f = rootProject.file("local.properties")
        if (f.exists()) {
            f.inputStream().use { load(it) }
        }
    }
    val sdkDir = localProps.getProperty("sdk.dir")
        ?: System.getenv("ANDROID_HOME")
        ?: System.getenv("ANDROID_SDK_ROOT")
        ?: "${System.getenv("LOCALAPPDATA")}\\Android\\Sdk"
    val ndkDir = System.getenv("ANDROID_NDK_HOME")
        ?: File(sdkDir, "ndk/27.2.12479018").absolutePath

    environment("ANDROID_HOME", sdkDir)
    environment("ANDROID_SDK_ROOT", sdkDir)
    environment("ANDROID_NDK_HOME", ndkDir)

    val isWindows = System.getProperty("os.name").lowercase().contains("win")
    val cargoBinDir = if (isWindows) {
        File("${System.getenv("USERPROFILE")}\\.cargo\\bin")
    } else {
        File("${System.getenv("HOME")}/.cargo/bin")
    }
    val cargoExe = if (isWindows) {
        val candidate = File(cargoBinDir, "cargo.exe")
        if (candidate.exists()) candidate.absolutePath else "cargo"
    } else {
        val candidate = File(cargoBinDir, "cargo")
        if (candidate.exists()) candidate.absolutePath else "cargo"
    }

    val currentPath = System.getenv("PATH") ?: ""
    if (cargoBinDir.exists()) {
        environment("PATH", "${cargoBinDir.absolutePath}${File.pathSeparator}$currentPath")
    }

    commandLine(
        cargoExe,
        "ndk",
        "-t", "arm64-v8a",
        "--platform", "30",
        "-o", jniLibsDir.absolutePath,
        "build", "--release"
    )

    inputs.dir(rootProject.file("rust/crates"))
    inputs.dir(rootProject.file("shaders"))
    inputs.file(rootProject.file("rust/Cargo.toml"))
    outputs.file(File(jniLibsDir, "arm64-v8a/libcinemacam_core.so"))
}

tasks.matching {
    it.name == "preBuild" || (it.name.startsWith("merge") && it.name.endsWith("JniLibFolders"))
}.configureEach {
    dependsOn(buildRustJni)
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.10.01")
    implementation(composeBom)

    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
}
