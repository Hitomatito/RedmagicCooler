import java.io.FileInputStream
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val keystorePropertiesFile = rootProject.file("keystore.properties")
val keystoreProperties = Properties().apply {
    if (keystorePropertiesFile.exists()) {
        FileInputStream(keystorePropertiesFile).use { load(it) }
    }
}

val rustJniLibsDir = layout.buildDirectory.dir("generated/rust/jniLibs")

android {
    namespace = "com.hitomatito.redmagicooler"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "com.hitomatito.redmagicooler"
        minSdk = 24
        targetSdk = 37
        versionCode = 10
        versionName = "1.5.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (keystorePropertiesFile.exists()) {
            create("release") {
                storeFile = file(keystoreProperties.getProperty("storeFile"))
                storePassword = keystoreProperties.getProperty("storePassword")
                keyAlias = keystoreProperties.getProperty("keyAlias")
                keyPassword = keystoreProperties.getProperty("keyPassword")
                enableV2Signing = true
                enableV3Signing = true
                enableV4Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = if (keystorePropertiesFile.exists()) {
                signingConfigs.getByName("release")
            } else {
                null
            }
        }
    }
    packaging {
        jniLibs {
            keepDebugSymbols += "**/libandroidx.graphics.path.so"
        }
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets["main"].jniLibs.srcDir(rustJniLibsDir.get().asFile)
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.work.runtime.ktx)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.windowsizeclass)
    implementation(libs.androidx.compose.material.icons.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.androidx.navigation.compose)
    // El AAR incluye libjnidispatch.so para Android; el JAR no lo trae.
    implementation(libs.jna) { artifact { type = "aar" } }
    // Los tests JVM necesitan además el JAR con el dispatch de escritorio.
    testImplementation(libs.jna)
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.junit)
    androidTestImplementation(libs.androidx.espresso.core)
    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    debugImplementation(libs.androidx.compose.ui.tooling)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}

// El núcleo térmico Rust se construye para host en los tests JVM; los .so de
// Android se generan en su propia tarea por ABI (ver rust/thermal-core).
val rustDir = rootProject.file("rust")
val rustHostDir = layout.buildDirectory.dir("generated/rust/host")

val buildRustHost by tasks.registering(Exec::class) {
    workingDir = rustDir
    commandLine("cargo", "build", "--locked", "--quiet", "--manifest-path", "thermal-core/Cargo.toml")
    doLast {
        val target = rustHostDir.get().asFile
        target.mkdirs()
        File(rustDir, "thermal-core/target/debug/libthermal_core.so")
            .copyTo(File(target, "libthermal_core.so"), overwrite = true)
    }
}

tasks.withType<Test>().configureEach {
    dependsOn(buildRustHost)
    systemProperty("jna.library.path", rustHostDir.get().asFile.absolutePath)
}

// Un cdylib por ABI, con el linker del NDK y carpetas de target separadas.
val ndkRoot = providers.provider {
    val sdk = providers.environmentVariable("ANDROID_HOME").orNull
        ?: providers.environmentVariable("ANDROID_SDK_ROOT").orNull
        ?: File(System.getProperty("user.home"), "Android/Sdk").absolutePath
    File(sdk, "ndk").listFiles()?.filter { it.isDirectory }?.maxOrNull()
        ?: error("NDK no encontrado en $sdk/ndk")
}
val rustAbiTargets = mapOf(
    "arm64-v8a" to ("aarch64-linux-android" to "aarch64-linux-android21-clang"),
    "armeabi-v7a" to ("armv7-linux-androideabi" to "armv7a-linux-androideabi21-clang"),
    "x86" to ("i686-linux-android" to "i686-linux-android21-clang"),
    "x86_64" to ("x86_64-linux-android" to "x86_64-linux-android21-clang"),
)
val rustAbiTasks = rustAbiTargets.map { (abi, spec) ->
    val (triple, driver) = spec
    val targetDir = rootProject.file("rust/target-android/$abi")
    tasks.register<Exec>("buildRust_" + abi.replace('-', '_')) {
        workingDir = rustDir
        val linker = File(ndkRoot.get(), "toolchains/llvm/prebuilt/linux-x86_64/bin/$driver").absolutePath
        environment("CARGO_TARGET_" + triple.uppercase().replace('-', '_') + "_LINKER", linker)
        environment.remove("RUSTFLAGS")
        environment.remove("CARGO_ENCODED_RUSTFLAGS")
        commandLine(
            "cargo", "build", "--locked", "--quiet", "--release",
            "--target", triple,
            "--manifest-path", "thermal-core/Cargo.toml",
            "--target-dir", targetDir.absolutePath,
        )
        doLast {
            val from = File(targetDir, "$triple/release/libthermal_core.so")
            val to = File(rustJniLibsDir.get().asFile, "$abi/libthermal_core.so")
            to.parentFile.mkdirs()
            from.copyTo(to, overwrite = true)
        }
    }
}
val buildRustAndroid by tasks.registering {
    dependsOn(rustAbiTasks)
}

tasks.named("preBuild") {
    dependsOn(buildRustAndroid)
}
