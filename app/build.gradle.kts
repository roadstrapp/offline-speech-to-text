import java.io.FileInputStream
import java.security.MessageDigest

plugins {
    id("com.android.application")
}

// Normal APKs stay small. Speech models are downloaded once into app-private
// storage and survive ordinary APK updates. A maintainer can still opt into a
// bundled-model build for controlled offline testing.
val includeBundledModel = providers.gradleProperty("includeBundledModel")
    .orNull?.toBooleanStrictOrNull() ?: false
// Opt-in side-by-side debug installation for IME/device tests. The default
// debug and every release build retain the production application ID.
val isolatedDebugPackage = providers.gradleProperty("isolatedDebugPackage")
    .orNull?.toBooleanStrictOrNull() ?: false

// Explicitly bundled experimental cleanup; both the shipping and isolated validation
// builds use the same verified assets and native library when enabled.
val includeCleanupPreview = providers.gradleProperty("includeCleanupPreview")
    .orNull?.toBooleanStrictOrNull() ?: false
val cleanupPreviewAssets = providers.gradleProperty("cleanupPreviewAssets")

android {
    namespace = "dev.notune.transcribe"
    compileSdk = 36
    // Preserve the production native toolchain and its 16 KiB-compatible libc++.
    ndkVersion = "29.0.14206865"

    defaultConfig {
        applicationId = "app.offlinespeechtotext"
        minSdk = 26
        targetSdk = 36
        versionCode = 82
        versionName = "0.32.6"
        testInstrumentationRunner = "dev.notune.transcribe.AutoStopDeviceInstrumentation"
        buildConfigField("boolean", "HAS_BUNDLED_MODEL", includeBundledModel.toString())
        buildConfigField("boolean", "HAS_CLEANUP_PREVIEW", includeCleanupPreview.toString())
        manifestPlaceholders["cleanupPreviewEnabled"] = includeCleanupPreview.toString()
        manifestPlaceholders["appLabel"] = "@string/app_name"
        ndk {
            abiFilters += "arm64-v8a"
        }
    }

    signingConfigs {
        create("release") {
            val configuredKeystore = System.getenv("OSTT_KEYSTORE_FILE")
            val ksFile = configuredKeystore?.let { file(it) }
                ?: rootProject.file("release.keystore")
            if (ksFile.exists()) {
                storeFile = ksFile
                // Keep credential validation lazy: a checkout that happens to
                // contain a release key must still configure debug/test tasks
                // without production-signing environment variables.
                storePassword = System.getenv("STORE_PASS")
                keyAlias = System.getenv("KEY_ALIAS")
                keyPassword = System.getenv("KEY_PASS")
            }
        }
    }

    testBuildType = if (isolatedDebugPackage) "debug" else "release"

    buildTypes {
        debug {
            if (isolatedDebugPackage) {
                applicationIdSuffix = ".validation"
                if (includeCleanupPreview) {
                    manifestPlaceholders["appLabel"] = "@string/cleanup_preview_app_name"
                }
                isMinifyEnabled = true
                isShrinkResources = true
                proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            }
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            if (!providers.gradleProperty("unsignedValidation").map(String::toBoolean).getOrElse(false)) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        buildConfig = true
        aidl = true
    }

    lint {
        // The maintained locale sets are intentionally partial. Android falls
        // back to the complete English resources for untranslated strings.
        disable += "MissingTranslation"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_1_8
        targetCompatibility = JavaVersion.VERSION_1_8
    }

    // Source sets — the Rust-built .so files land in jniLibs via cargo-ndk
    sourceSets {
        getByName("main") {
            jniLibs.srcDirs("src/main/jniLibs")
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = false          // extractNativeLibs=false (16KB safe)
            keepDebugSymbols += "**/*.so"
        }
    }

    // Play Asset Delivery: large model files go into a separate asset pack
    // so the base module stays under the 200 MB Play Store limit.
    if (includeBundledModel) {
        assetPacks += listOf(":model_assets")
    }
}

// For APK builds (assemble/install), asset packs are ignored by AGP so we
// must include the asset-pack assets as an extra source directory.  For
// bundle builds the asset pack module handles delivery and we must NOT add
// the directory here (would cause duplicate-resource errors).
val isBundle = gradle.startParameter.taskNames.any {
    it.contains("bundle", ignoreCase = true)
}
if (!isBundle && includeBundledModel) {
    android.sourceSets.getByName("main") {
        assets.srcDirs(
            "src/main/assets",
            rootProject.file("model_assets/src/main/assets")
        )
    }
}

dependencies {
    // Material Components (Material 3 / Material You). Pulls in AppCompat.
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.core:core:1.15.0")

    // Material/AppCompat transitively pull the legacy kotlin-stdlib-jdk7/jdk8:1.6.21
    // (via kotlinx-coroutines-android), whose classes were folded into
    // kotlin-stdlib in Kotlin 1.8 — causing duplicate-class build failures.
    // Align them with the resolved kotlin-stdlib (1.8.22), where they are empty
    // stubs. See https://kotlinlang.org/docs/whatsnew18.html#kotlin-stdlib
    constraints {
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk7:1.8.22")
        implementation("org.jetbrains.kotlin:kotlin-stdlib-jdk8:1.8.22")
    }
}

// ---------------------------------------------------------------------------
// Rust / cargo-ndk build task
// ---------------------------------------------------------------------------

val ndkDir = project.findProperty("ndk.dir")?.toString()
    ?: System.getenv("ANDROID_NDK_HOME")
    ?: System.getenv("ANDROID_NDK")
    ?: android.ndkDirectory.absolutePath
val graniteCtcPrebuilt = providers.gradleProperty("graniteCtcNativeRoot")
    .map { rootProject.file(it) }
    .orNull
val graniteCtcNativeRoot = graniteCtcPrebuilt
    ?: layout.buildDirectory.dir("granite-ctc").get().asFile
val graniteCtcCrate = providers.gradleProperty("graniteCtcCrate")
    .map { rootProject.file(it) }
    .orNull

fun nativeVariant(name: String) = tasks.register<Exec>("cargoNdkBuild$name") {
    description = "Build the $name Rust native backend via cargo-ndk"
    group = "build"
    val prefix = graniteCtcNativeRoot.resolve(name)
    workingDir = rootProject.projectDir
    environment("ANDROID_NDK_HOME", ndkDir)
    environment("ANDROID_NDK_ROOT", ndkDir)
    environment("ANDROID_NDK", ndkDir)
    // The Rust sys crate watches the external link JSON but not the archives.
    // Replacing a verified prebuild in place must relink native code too.
    val target = layout.buildDirectory.dir("rust-$name").get().asFile
    val cargo = this
    doFirst {
        val archives = prefix.resolve("granite-ctc-archives.sha256").readBytes()
        val key = MessageDigest.getInstance("SHA-256").digest(archives)
            .joinToString("") { "%02x".format(it) }
        cargo.environment("CARGO_TARGET_DIR", target.resolve(key))
    }
    environment("TRANSCRIBE_DIR", prefix.absolutePath)
    val packagedName = if (name == "Armv8") {
        "libandroid_transcribe_app_armv8.so"
    } else {
        "libandroid_transcribe_app_dotprod.so"
    }
    environment("RUSTFLAGS", "-C link-arg=-Wl,-soname,$packagedName")
    val output = layout.buildDirectory.dir("jni-$name").get().asFile
    commandLine("cargo", "ndk", "-t", "arm64-v8a", "-o", output.absolutePath,
        "build", "--release", "--features", "granite-ctc-emissions")
    outputs.dir(output)
    outputs.upToDateWhen { false }
}

fun prepareGraniteCtc(name: String) = tasks.register<Exec>("prepareGraniteCtc$name") {
    description = "Prepare the pinned $name Granite CTC native archive"
    group = "build"
    workingDir = rootProject.projectDir
    val tools = rootProject.file("tools/granite-ctc")
    val script = tools.resolve("native-archive.sh")
    val mode = if (graniteCtcPrebuilt == null) "stage" else "verify"
    commandLine("bash", script.absolutePath, mode, graniteCtcNativeRoot.absolutePath,
        name, ndkDir, graniteCtcCrate?.absolutePath ?: "-")
    inputs.files(script, tools.resolve("observer.patch"), tools.resolve("encoder.patch"), rootProject.file("Cargo.lock"),
        File(ndkDir, "source.properties"))
    if (graniteCtcPrebuilt == null) {
        graniteCtcCrate?.let { inputs.file(it) }
        outputs.dir(graniteCtcNativeRoot.resolve(name))
    }
}

val prepareGraniteCtcArmv8 = prepareGraniteCtc("Armv8")
val prepareGraniteCtcDotprod = prepareGraniteCtc("Dotprod")
val cargoNdkBuildArmv8 = nativeVariant("Armv8")
val cargoNdkBuildDotprod = nativeVariant("Dotprod")
cargoNdkBuildArmv8.configure { dependsOn(prepareGraniteCtcArmv8) }
cargoNdkBuildDotprod.configure { dependsOn(prepareGraniteCtcDotprod) }

val compileCpuProbe by tasks.registering(Exec::class) {
    description = "Build the baseline CPU feature probe"
    group = "build"
    val source = project.file("src/main/cpp/cpu_features_probe.c")
    val outputDir = layout.buildDirectory.dir("jni-Probe/arm64-v8a").get().asFile
    val output = File(outputDir, "libostt_cpu_probe.so")
    doFirst { outputDir.mkdirs() }
    commandLine(
        "$ndkDir/toolchains/llvm/prebuilt/linux-x86_64/bin/clang",
        "--target=aarch64-linux-android26",
        "-shared", "-fPIC", "-Oz",
        "-Wl,-soname,libostt_cpu_probe.so",
        source.absolutePath,
        "-o", output.absolutePath
    )
    inputs.file(source)
    outputs.file(output)
}

val cargoNdkBuild by tasks.registering {
    description = "Build and package baseline and optimized native backends"
    group = "build"
    dependsOn(cargoNdkBuildArmv8, cargoNdkBuildDotprod, compileCpuProbe)
    doLast {
        val destDir = project.file("src/main/jniLibs/arm64-v8a")
        destDir.mkdirs()
        File(destDir, "libandroid_transcribe_app.so").delete()
        val armv8Source = layout.buildDirectory.file(
            "jni-Armv8/arm64-v8a/libandroid_transcribe_app.so").get().asFile
        val dotprodSource = layout.buildDirectory.file(
            "jni-Dotprod/arm64-v8a/libandroid_transcribe_app.so").get().asFile
        if (!armv8Source.isFile) {
            throw GradleException("Baseline native backend missing: ${armv8Source.absolutePath}")
        }
        if (!dotprodSource.isFile) {
            throw GradleException("Optimized native backend missing: ${dotprodSource.absolutePath}")
        }
        copy {
            from(armv8Source)
            into(destDir)
            rename { "libandroid_transcribe_app_armv8.so" }
        }
        copy {
            from(dotprodSource)
            into(destDir)
            rename { "libandroid_transcribe_app_dotprod.so" }
        }
        val probeSource = layout.buildDirectory.file(
            "jni-Probe/arm64-v8a/libostt_cpu_probe.so").get().asFile
        if (!probeSource.isFile) {
            throw GradleException("CPU feature probe missing: ${probeSource.absolutePath}")
        }
        probeSource.copyTo(File(destDir, "libostt_cpu_probe.so"), overwrite = true)
        val libcpp = file("$ndkDir/toolchains/llvm/prebuilt/linux-x86_64/sysroot/usr/lib/aarch64-linux-android/libc++_shared.so")
        if (!libcpp.exists()) {
            throw GradleException("libc++_shared.so not found in NDK at: ${libcpp.absolutePath}")
        }
        libcpp.copyTo(File(destDir, "libc++_shared.so"), overwrite = true)
        val strip = file("$ndkDir/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip")
        if (!strip.isFile) throw GradleException("NDK debug-strip tool missing")
        destDir.listFiles { f -> f.name.endsWith(".so") }!!.forEach { lib ->
            val code = ProcessBuilder(strip.absolutePath, "--strip-debug", lib.absolutePath)
                .inheritIO().start().waitFor()
            if (code != 0) throw GradleException("Native debug stripping failed: ${lib.name}")
        }
        println("Packaged baseline and optimized native backends")
    }
}

// Wire the cargo-ndk build into the Android build lifecycle
tasks.named("preBuild") {
    dependsOn(cargoNdkBuild)
}

// Build just one additional baseline ARM64 library, separately from both speech backends.
if (includeCleanupPreview) {
    val previewDir = layout.buildDirectory.dir("cleanup-preview")
    val verifyCleanupAssets by tasks.registering {
        doLast {
            val folder = file(cleanupPreviewAssets.get()).resolve("cleanup-v3")
            val pinned = mapOf(
                "cleanup_tagger_v3.int8.onnx" to "432c7dcecd4e28af0f6a54af746636ba760f087ccdd08b239cd8485c68e927b7",
                "runtime.json" to "257880bae3920c19d96a77b5e81ed3024762b5f26c0d88775b7bc529e80b4d3c",
                "tokenizer.json" to "688b8465db1b50e35d32988347ece2923244b57f4f00db0dffde1b51940ffcbe"
            )
            val destination = previewDir.get().asFile.resolve("assets/cleanup-v3")
            destination.mkdirs()
            for ((name, expected) in pinned) {
                val source = folder.resolve(name)
                require(source.isFile) { "Missing exact preview model: $name" }
                val digest = MessageDigest.getInstance("SHA-256")
                source.inputStream().use { stream ->
                    val bytes = ByteArray(32768)
                    while (true) {
                        val n = stream.read(bytes)
                        if (n < 0) break
                        digest.update(bytes, 0, n)
                    }
                }
                require(digest.digest().joinToString("") { "%02x".format(it) } == expected) {
                    "Preview model digest mismatch: $name"
                }
                source.copyTo(destination.resolve(name), overwrite = true)
            }
            rootProject.file("cleanup-tagger/LICENSE-HEX").copyTo(destination.resolve("LICENSE-HEX"), overwrite = true)
            rootProject.file("cleanup-preview-native/LICENSE-model-APACHE-2.0").copyTo(destination.resolve("LICENSE-model-APACHE-2.0"), overwrite = true)
            rootProject.file("cleanup-preview-native/MODEL-NOTICE").copyTo(destination.resolve("MODEL-NOTICE"), overwrite = true)
        }
    }
    val cargoCleanupPreview by tasks.registering(Exec::class) {
        workingDir = rootProject.file("cleanup-preview-native")
        environment("ANDROID_NDK_HOME", ndkDir)
        environment("ANDROID_NDK_ROOT", ndkDir)
        environment("ANDROID_NDK", ndkDir)
        environment("CARGO_TARGET_DIR", previewDir.get().asFile.resolve("rust"))
        environment("RUSTFLAGS", "-C link-arg=-Wl,-z,max-page-size=16384")
        commandLine("cargo", "ndk", "-t", "arm64-v8a", "-o",
            previewDir.get().asFile.resolve("jni").absolutePath, "build", "--release", "--locked")
    }
    android.sourceSets.getByName("main") {
        assets.srcDir(previewDir.map { it.dir("assets") })
        jniLibs.srcDir(previewDir.map { it.dir("jni") })
    }
    tasks.configureEach { if (name == "preBuild") dependsOn(verifyCleanupAssets, cargoCleanupPreview) }
}

// ---------------------------------------------------------------------------
// Model asset download task
// ---------------------------------------------------------------------------

data class ModelFile(val name: String, val size: Long, val sha256: String)

// The bundled GGUF goes into the model_assets asset pack so the base module
// stays under the Play Store 200 MB compressed-download limit.
val modelPackFiles = listOf(
    ModelFile("parakeet-tdt-0.6b-v3-Q4_K_M.gguf", 485425504L,
        "b68557be1e3c40207fd7c4bd9d63f1d3316b963f15325bfb0cc16a8bb0ffd181"),
)

val huggingFaceRepo = "https://huggingface.co/handy-computer/parakeet-tdt-0.6b-v3-gguf/resolve/85ac09ea12fc4b1112fa76810059364bc6adc9de"

fun downloadToDir(assetsDir: File, files: List<ModelFile>) {
    assetsDir.mkdirs()
    val expectedNames = files.map { it.name }.toSet()
    assetsDir.listFiles { file -> file.extension.equals("gguf", ignoreCase = true) }
        ?.filterNot { it.name in expectedNames }
        ?.forEach {
            println("  - Removing superseded bundled model ${it.name}")
            if (!it.delete()) throw GradleException("Failed to remove superseded model ${it.name}")
        }
    files.forEach { model ->
        val destFile = File(assetsDir, model.name)
        if (destFile.exists() && destFile.length() != model.size) {
            println("  ✗ ${model.name} size mismatch, re-downloading...")
            destFile.delete()
        }
        if (destFile.exists()) {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(destFile).use { fis ->
                val buf = ByteArray(8192)
                var read: Int
                while (fis.read(buf).also { read = it } != -1) {
                    digest.update(buf, 0, read)
                }
            }
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            if (hash == model.sha256) {
                println("  ✓ ${model.name} already downloaded and verified")
                return@forEach
            } else {
                println("  ✗ ${model.name} checksum mismatch, re-downloading...")
                destFile.delete()
            }
        }

        if (!destFile.exists()) {
            println("  ↓ Downloading ${model.name}...")
            val downloadUrl = "$huggingFaceRepo/${model.name}?download=true"
            val proc = ProcessBuilder("curl", "-L", "-f", "-o", destFile.absolutePath, downloadUrl)
                .inheritIO()
                .start()
            val exitCode = proc.waitFor()
            if (exitCode != 0) {
                throw GradleException("Failed to download ${model.name} (curl exit code $exitCode)")
            }

            if (destFile.length() != model.size) {
                destFile.delete()
                throw GradleException(
                    "Size verification failed for ${model.name}: expected ${model.size} bytes"
                )
            }
            if (model.sha256.isNotEmpty()) {
                val digest = MessageDigest.getInstance("SHA-256")
                FileInputStream(destFile).use { fis ->
                    val buf = ByteArray(8192)
                    var read: Int
                    while (fis.read(buf).also { read = it } != -1) {
                        digest.update(buf, 0, read)
                    }
                }
                val hash = digest.digest().joinToString("") { "%02x".format(it) }
                if (hash != model.sha256) {
                    throw GradleException(
                        "Checksum verification failed for ${model.name}:\n" +
                        "  Expected: ${model.sha256}\n" +
                        "  Got:      $hash"
                    )
                }
                println("  ✓ ${model.name} verified")
            }
        }
    }
}

val downloadModels by tasks.registering {
    description = "Download the built-in speech model (GGUF)"
    group = "build"

    // The GGUF -> asset pack (separate install-time delivery)
    val packAssetsDir = rootProject.file("model_assets/src/main/assets/builtin-model")

    outputs.dir(packAssetsDir)

    doLast {
        downloadToDir(packAssetsDir, modelPackFiles)
    }
}

tasks.named("preBuild") {
    if (includeBundledModel) {
        dependsOn(downloadModels)
    }
}
