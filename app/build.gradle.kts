import java.io.File
import java.net.URI
import java.util.zip.ZipFile

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.kotlin.plugin.serialization")
    id("com.google.devtools.ksp")
    id("androidx.baselineprofile")
    id("com.google.gms.google-services") apply false
    id("com.google.firebase.crashlytics") apply false
}

// The fdroid flavor's dependencies already exclude Firebase (see the "githubImplementation"
// entries below), but the google-services/crashlytics Gradle plugins process google-services.json
// project-wide regardless of flavor, so they must be skipped outright rather than merely left off
// a flavor's classpath. F-Droid's own build server builds with -Pandcode.fdroidBuild=true (see the
// `gradleprops` field this project's future fdroiddata metadata will declare) to produce a build
// with no Firebase/Google Play services code at all.
val isFdroidBuild = providers.gradleProperty("andcode.fdroidBuild").orNull.toBoolean()
if (!isFdroidBuild) {
    apply(plugin = "com.google.gms.google-services")
    apply(plugin = "com.google.firebase.crashlytics")
}

// When set, the native runtime payload (proot, libtalloc, libandroid-shmem) is built from
// source by scripts/build_android_runtime_native_debs.sh before Gradle runs, and this build
// extracts those .deb files instead of downloading them from the Termux mirror. F-Droid's
// build server and the release workflow set this; local and CI test builds keep the
// pinned-mirror path so they do not need an NDK.
val useSourceNativeLibs = providers.gradleProperty("andcode.sourceNativeLibs").orNull.toBoolean()

val repoRoot = rootProject.projectDir
val sourceNativeDebsDir = repoRoot.resolve("build/termux-debs")
val pythonExecutable = "python3"
val outputDirArg = "--output-dir"
val outputArg = "--output"
val githubClientIdEnv = "GITHUB_CLIENT_ID"
val stringBuildConfigType = "String"
val releaseSigningName = "release"
val distributionDimension = "distribution"
val githubFlavorName = "github"
val fdroidFlavorName = "fdroid"
val githubClientId =
    (
        System.getenv(githubClientIdEnv)
            ?: findProperty(githubClientIdEnv)?.toString()
            ?: ""
    ).trim()
val generatedRuntimeAssets = rootProject.layout.buildDirectory.dir("generated/runtime-assets")
val generatedRuntimeJni = rootProject.layout.buildDirectory.dir("generated/runtime-jni")
val generatedPlayRuntimeJni = rootProject.layout.buildDirectory.dir("generated/play-runtime-jni")
val generatedPlayLoader32 = rootProject.layout.buildDirectory.dir("generated/play-proot-loader32")
val playNdkVersion = "28.2.13676358"
val playNdk = androidComponents.sdkComponents.sdkDirectory.map { it.dir("ndk/$playNdkVersion") }
val generatedPlayRuntimeAssets = rootProject.layout.buildDirectory.dir("generated/play-runtime-assets")
val generatedPlayQemuPayload = rootProject.layout.buildDirectory.dir("generated/play-qemu-payload")
val generatedPlayQemuJni = rootProject.layout.buildDirectory.dir("generated/play-qemu-jni")
val generatedPlayPatchelf = rootProject.layout.buildDirectory.file("generated/play-tools/patchelf")
val generatedPlayApkCacheAssets = rootProject.layout.buildDirectory.dir("generated/play-apk-cache-assets")
val playReportEndpoint =
    (
        System.getenv(
            "AND_CODE_PLAY_REPORT_ENDPOINT",
        ) ?: findProperty("AND_CODE_PLAY_REPORT_ENDPOINT")?.toString() ?: ""
    ).trim()
if (playReportEndpoint.isNotEmpty()) {
    val endpoint = URI(playReportEndpoint)
    require(
        endpoint.scheme == "https" && !endpoint.host.isNullOrBlank() && endpoint.userInfo == null && endpoint.query == null && endpoint.fragment == null && endpoint.path == "/v1/reports",
    ) {
        "AND_CODE_PLAY_REPORT_ENDPOINT must be an HTTPS URL ending in /v1/reports without credentials, query, or fragment"
    }
}

// The directory may supply archive bytes, not a trust anchor. The checked-in
// Play manifest chooses the source and digest of each ABI.
val playOpenCodeSourceDir = providers.environmentVariable("AND_CODE_PLAY_OPENCODE_SOURCE_DIR")
val preparePlayRuntimeAssets =
    tasks.register<Exec>("preparePlayRuntimeAssets") {
        val manifest = repoRoot.resolve("app/src/play/assets/local-runtime-manifest.json")
        inputs.file(manifest)
        inputs.file(repoRoot.resolve("scripts/prepare_play_runtime_assets.py"))
        inputs.dir(playOpenCodeSourceDir.map { repoRoot.resolve(it) }).optional()
        outputs.dir(generatedPlayRuntimeAssets)
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_play_runtime_assets.py").absolutePath,
            "--manifest",
            manifest.absolutePath,
            outputDirArg,
            generatedPlayRuntimeAssets.get().asFile.absolutePath,
        )
        playOpenCodeSourceDir.orNull?.let { directory ->
            args("--opencode-source-dir", repoRoot.resolve(directory).absolutePath)
        }
    }

val preparePlayApkCache =
    tasks.register<Exec>("preparePlayApkCache") {
        val lock = repoRoot.resolve("runtime_tools/play-apk-cache.lock.json")
        val indexes = repoRoot.resolve("runtime_tools/play-apk-indexes")
        dependsOn(preparePlayRuntimeAssets)
        inputs.file(lock)
        inputs.dir(indexes)
        inputs.dir(generatedPlayRuntimeAssets)
        inputs.file(repoRoot.resolve("scripts/prepare_play_apk_cache.py"))
        outputs.dir(generatedPlayApkCacheAssets)
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_play_apk_cache.py").absolutePath,
            "--lock",
            lock.absolutePath,
            "--indexes",
            indexes.absolutePath,
            "--base-assets",
            generatedPlayRuntimeAssets.get().asFile.absolutePath,
            outputDirArg,
            generatedPlayApkCacheAssets.get().asFile.absolutePath,
            "--cache-dir",
            rootProject.layout.buildDirectory.dir("play-apk-downloads").get().asFile.absolutePath,
        )
    }

// Play's x86_64 16 KB fallback uses a pinned, isolated QEMU user-mode runtime.
val preparePlayPatchelf =
    tasks.register<Exec>("preparePlayPatchelf") {
        inputs.file(repoRoot.resolve("scripts/prepare_play_patchelf.py"))
        outputs.file(generatedPlayPatchelf)
        doFirst { generatedPlayPatchelf.get().asFile.delete() }
        commandLine(pythonExecutable, repoRoot.resolve("scripts/prepare_play_patchelf.py"), outputArg, generatedPlayPatchelf.get().asFile)
    }

val preparePlayQemuPayload =
    tasks.register<Exec>("preparePlayQemuPayload") {
        inputs.file(repoRoot.resolve("scripts/prepare_play_qemu_experiment.py"))
        inputs.file(repoRoot.resolve("runtime_tools/termux_assets.py"))
        inputs.file(repoRoot.resolve("runtime_tools/play-qemu-experiment.lock.json"))
        outputs.dir(generatedPlayQemuPayload)
        doFirst { generatedPlayQemuPayload.get().asFile.deleteRecursively() }
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_play_qemu_experiment.py"),
            outputArg,
            generatedPlayQemuPayload.get().asFile,
            "--cache-dir",
            rootProject.layout.buildDirectory.dir("play-qemu-downloads").get().asFile,
        )
    }

val preparePlayQemuJni =
    tasks.register<Exec>("preparePlayQemuJni") {
        dependsOn(preparePlayPatchelf, preparePlayQemuPayload)
        inputs.dir(generatedPlayQemuPayload)
        inputs.file(generatedPlayPatchelf)
        inputs.file(repoRoot.resolve("scripts/prepare_play_qemu_native_libs.py"))
        inputs.file(repoRoot.resolve("scripts/check_android_elf_alignment.py"))
        inputs.file(repoRoot.resolve("scripts/check_play_guest_elf_alignment.py"))
        outputs.dir(generatedPlayQemuJni)
        doFirst { generatedPlayQemuJni.get().asFile.deleteRecursively() }
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_play_qemu_native_libs.py"),
            "--payload",
            generatedPlayQemuPayload.get().asFile,
            outputArg,
            generatedPlayQemuJni.get().dir("x86_64").asFile,
            "--patchelf",
            generatedPlayPatchelf.get().asFile,
        )
    }

val prepareOpenCodeRuntimeAssets =
    tasks.register<Exec>("prepareOpenCodeRuntimeAssets") {
        inputs.file(repoRoot.resolve("runtime_tools/termux_assets.py"))
        inputs.file(repoRoot.resolve("runtime_tools/termux_assets.lock.json"))
        inputs.file(repoRoot.resolve("scripts/prepare_android_runtime_assets.py"))
        outputs.dir(generatedRuntimeAssets)
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_android_runtime_assets.py").absolutePath,
            outputDirArg,
            generatedRuntimeAssets.get().asFile.absolutePath,
            "--lock-file",
            repoRoot.resolve("runtime_tools/termux_assets.lock.json").absolutePath,
        )
        if (useSourceNativeLibs) {
            inputs.dir(sourceNativeDebsDir)
            args("--local-debs-dir", sourceNativeDebsDir.absolutePath)
        }
    }

val prepareOpenCodeRuntimeNativeLibs =
    tasks.register<Exec>("prepareOpenCodeRuntimeNativeLibs") {
        dependsOn(prepareOpenCodeRuntimeAssets)
        inputs.dir(generatedRuntimeAssets)
        inputs.file(repoRoot.resolve("scripts/prepare_android_runtime_native_libs.py"))
        outputs.dir(generatedRuntimeJni)
        commandLine(
            pythonExecutable,
            repoRoot.resolve("scripts/prepare_android_runtime_native_libs.py").absolutePath,
            "--linux-assets-dir",
            generatedRuntimeAssets.get().asFile.absolutePath,
            outputDirArg,
            generatedRuntimeJni.get().asFile.absolutePath,
        )
    }

// Both Play artifacts build the PRoot compat loaders from the pinned Termux source.
val preparePlayProotLoader32 =
    tasks.register<Exec>("preparePlayProotLoader32") {
        val script = repoRoot.resolve("scripts/prepare_play_proot_loader32.py")
        inputs.file(script)
        inputs.file(repoRoot.resolve("scripts/check_android_elf_alignment.py"))
        inputs.file(playNdk.map { it.file("source.properties") })
        outputs.dir(generatedPlayLoader32)
        doFirst {
            generatedPlayLoader32.get().asFile.deleteRecursively()
            commandLine(
                pythonExecutable,
                script,
                "--ndk",
                playNdk.get().asFile,
                outputArg,
                generatedPlayLoader32.get().asFile,
                "--strip",
            )
        }
    }

val preparePlayRuntimeJni =
    tasks.register<Sync>("preparePlayRuntimeJni") {
        from(prepareOpenCodeRuntimeNativeLibs) {
            exclude("**/libopencode_android_proot_loader32.so")
        }
        from(preparePlayProotLoader32)
        into(generatedPlayRuntimeJni)
    }

val releaseStoreFile =
    (
        System.getenv("AND_CODE_STORE_FILE")
            ?: findProperty("AND_CODE_STORE_FILE")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseStorePassword =
    (
        System.getenv("AND_CODE_STORE_PASSWORD")
            ?: findProperty("AND_CODE_STORE_PASSWORD")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseKeyAlias =
    (
        System.getenv("AND_CODE_KEY_ALIAS")
            ?: findProperty("AND_CODE_KEY_ALIAS")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val releaseKeyPassword =
    (
        System.getenv("AND_CODE_KEY_PASSWORD")
            ?: findProperty("AND_CODE_KEY_PASSWORD")?.toString()
    )
        ?.takeIf { it.isNotBlank() }
val hasReleaseSigning =
    listOf(
        releaseStoreFile,
        releaseStorePassword,
        releaseKeyAlias,
        releaseKeyPassword,
    ).all { !it.isNullOrBlank() } &&
        releaseStoreFile!!.let { path ->
            val resolved =
                if (File(path).isAbsolute) {
                    File(path)
                } else {
                    File(rootProject.projectDir, path)
                }
            resolved.isFile
        }
val playStoreFile =
    (System.getenv("AND_CODE_PLAY_STORE_FILE") ?: findProperty("AND_CODE_PLAY_STORE_FILE")?.toString())?.takeIf {
        it.isNotBlank()
    }
val playStorePassword =
    (System.getenv("AND_CODE_PLAY_STORE_PASSWORD") ?: findProperty("AND_CODE_PLAY_STORE_PASSWORD")?.toString())?.takeIf { it.isNotBlank() }
val playKeyAlias =
    (System.getenv("AND_CODE_PLAY_KEY_ALIAS") ?: findProperty("AND_CODE_PLAY_KEY_ALIAS")?.toString())?.takeIf {
        it.isNotBlank()
    }
val playKeyPassword =
    (System.getenv("AND_CODE_PLAY_KEY_PASSWORD") ?: findProperty("AND_CODE_PLAY_KEY_PASSWORD")?.toString())?.takeIf { it.isNotBlank() }
val playSigningValues = listOf(playStoreFile, playStorePassword, playKeyAlias, playKeyPassword)
require(playSigningValues.all { it == null } || playSigningValues.all { it != null }) {
    "Incomplete Play signing configuration: provide all four AND_CODE_PLAY_* signing values or none."
}
val hasPlaySigning =
    playSigningValues.all { it != null }.also { configured ->
        require(!configured || rootProject.file(playStoreFile!!).isFile) {
            "Play signing keystore does not exist."
        }
    }

android {
    namespace = "com.yugahashimoto.andcode"
    // The Play variant targets API 36; the other distributions keep their existing target.
    compileSdk = 36

    // F-Droid's scanner rejects the encrypted "Dependency metadata" signing block AGP adds.
    dependenciesInfo {
        includeInApk = false
        includeInBundle = false
    }

    defaultConfig {
        applicationId = "com.yugahashimoto.andcode"
        minSdk = 26
        targetSdk = 35
        versionCode = 72
        versionName = "1.2.41"
        buildConfigField(stringBuildConfigType, githubClientIdEnv, "\"$githubClientId\"")
        buildConfigField(stringBuildConfigType, "PLAY_REPORT_ENDPOINT", "\"\"")

        // The on-device runtime (see ANDROID_ABIS in scripts/prepare_android_runtime_native_libs.py)
        // only exists for these two ABIs. Without the filter JNA and Vosk drag in libraries for
        // armeabi, mips, mips64, x86 and armeabi-v7a that nothing can use.
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
    }

    if (hasReleaseSigning) {
        signingConfigs {
            create(releaseSigningName) {
                val storeFilePath = releaseStoreFile!!
                storeFile =
                    if (File(storeFilePath).isAbsolute) {
                        File(storeFilePath)
                    } else {
                        File(rootProject.projectDir, storeFilePath)
                    }
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
                // Some third-party app store upload verifiers (e.g. APKPure) still read the
                // signer certificate via the legacy JAR (v1) signing block. AGP omits v1 by
                // default once minSdk >= 24, so it must be requested explicitly here.
                enableV1Signing = true
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }
    if (hasPlaySigning) {
        signingConfigs {
            create("playRelease") {
                storeFile = rootProject.file(playStoreFile!!)
                storePassword = playStorePassword
                keyAlias = playKeyAlias
                keyPassword = playKeyPassword
            }
        }
    }

    flavorDimensions += distributionDimension
    productFlavors {
        // Debug builds retain the debug signing config from their build type. Release signing
        // belongs to each distribution so the Play build cannot inherit an existing store key.
        create(githubFlavorName) {
            dimension = distributionDimension
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName(releaseSigningName)
        }
        create(fdroidFlavorName) {
            dimension = distributionDimension
            if (hasReleaseSigning) signingConfig = signingConfigs.getByName(releaseSigningName)
        }
        // Experimental only: not yet eligible for Play submission.
        create("play") {
            dimension = distributionDimension
            applicationIdSuffix = ".play"
            targetSdk = 36
            buildConfigField(stringBuildConfigType, "PLAY_REPORT_ENDPOINT", "\"$playReportEndpoint\"")
            if (hasPlaySigning) signingConfig = signingConfigs.getByName("playRelease")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
    }
    testOptions {
        unitTests {
            // android.util.Log is a stub on the unit test classpath and throws on every call.
            // Returning defaults instead lets tests exercise code that logs on its error paths.
            isReturnDefaultValues = true
            // ClaudePermissionHookScriptTest runs a guest script from the assets: without this input,
            // Gradle would keep an earlier result after the script changes.
            all { test ->
                test.inputs
                    .dir("src/main/assets/scripts")
                    .withPropertyName("guestScripts")
                    .withPathSensitivity(org.gradle.api.tasks.PathSensitivity.RELATIVE)
            }
        }
    }
    lint {
        // The androidx.startup Initializers are deliberately not auto-started: the manifest removes
        // their <meta-data> entries with tools:node="remove" so they cannot run inside
        // InitializationProvider (which fires before Application.onCreate, where the dependencies
        // they need are built). AndCodeApplication initializes them itself instead. Without this,
        // lintVitalRelease fails the check and no release APK can be produced.
        disable += "EnsureInitializerMetadata"
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
        freeCompilerArgs +=
            listOf(
                "-opt-in=androidx.compose.material3.ExperimentalMaterial3Api",
            )
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    sourceSets {
        getByName(githubFlavorName).java.srcDir("src/nonPlay/java")
        getByName(fdroidFlavorName).java.srcDir("src/nonPlay/java")
        getByName(githubFlavorName).jniLibs.srcDir(files(generatedRuntimeJni).builtBy(prepareOpenCodeRuntimeNativeLibs))
        getByName(fdroidFlavorName).jniLibs.srcDir(files(generatedRuntimeJni).builtBy(prepareOpenCodeRuntimeNativeLibs))
        getByName("play").jniLibs.srcDir(files(generatedPlayRuntimeJni).builtBy(preparePlayRuntimeJni))
        getByName("play").jniLibs.srcDir(files(generatedPlayQemuJni).builtBy(preparePlayQemuJni))
        // Reuse the no-op diagnostics implementations; Play does not include Firebase.
        getByName("play").java.srcDir("src/fdroid/java")
        getByName("play").assets.srcDir(files(generatedPlayRuntimeAssets).builtBy(preparePlayRuntimeAssets))
        getByName("play").assets.srcDir(files(generatedPlayApkCacheAssets).builtBy(preparePlayApkCache))
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
        jniLibs {
            useLegacyPackaging = true
        }
    }
    androidResources {
        noCompress += "tflite"
        noCompress += "tgz"
    }
}

// These plugins are applied project-wide for GitHub. Play has no Firebase dependencies or
// Firebase project; prevent the plugins from requiring a matching google-services client.
tasks.configureEach {
    if (name.contains("Play") &&
        (name.startsWith("process") && name.endsWith("GoogleServices") || name.contains("Crashlytics"))
    ) {
        enabled = false
    }
    // Android's sourceSets asset directory does not retain FileCollection task dependencies.
    // Asset merges and lint tasks consume the generated directory in a clean build.
    if (name.contains("Play") &&
        (
            (name.startsWith("merge") && name.endsWith("Assets")) ||
                name.startsWith("lint") ||
                (name.startsWith("generate") && name.contains("Lint") && name.endsWith("Model"))
        )
    ) {
        dependsOn(preparePlayRuntimeAssets, preparePlayApkCache)
    }
}

tasks.matching { it.name.startsWith("prePlay") && it.name.endsWith("Build") }.configureEach {
    dependsOn(preparePlayRuntimeJni, preparePlayQemuJni)
}
tasks.matching {
    (it.name.startsWith("preGithub") || it.name.startsWith("preFdroid")) && it.name.endsWith("Build")
}.configureEach {
    dependsOn(prepareOpenCodeRuntimeNativeLibs)
}

dependencies {
    // Core Android
    implementation("androidx.core:core-ktx:1.15.0")

    // Firebase (github flavor only - the fdroid flavor ships with no Firebase/Google Play
    // services code so it can be built from source by F-Droid's own build server).
    // 34.17.0 pulls Play Services Measurement compiled with Kotlin 2.2 metadata, while this
    // project is currently on Kotlin 2.0/KSP 2.0. Keep the Firebase stack on the compatible
    // 33.6 line until the Android build toolchain is upgraded together.
    "githubImplementation"(platform("com.google.firebase:firebase-bom:33.6.0"))
    "githubImplementation"("com.google.firebase:firebase-analytics")
    "githubImplementation"("com.google.firebase:firebase-crashlytics")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-process:2.8.7")
    implementation("androidx.savedstate:savedstate-ktx:1.2.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.startup:startup-runtime:1.2.0")
    implementation("androidx.profileinstaller:profileinstaller:1.4.1")

    // Compose
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    // Navigation
    implementation("androidx.navigation:navigation-compose:2.8.5")

    // Networking
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("com.squareup.okhttp3:okhttp-sse:4.12.0")
    add("playImplementation", "com.squareup.okhttp3:okhttp-tls:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    implementation("org.apache.commons:commons-compress:1.27.1")
    implementation("org.tukaani:xz:1.9")

    // QR code scanning for connection setup
    implementation("com.journeyapps:zxing-android-embedded:4.3.0")

    // Encrypted SharedPreferences
    implementation("androidx.security:security-crypto:1.1.0-alpha06")
    implementation("androidx.documentfile:documentfile:1.0.1")

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")

    // Vosk (wake word detection). The speech model is downloaded on first use rather than
    // packaged: the smallest usable pair is about 90 MB against a 37 MB APK, and it is only
    // needed by people who switch the wake word on.
    implementation("com.alphacephei:vosk-android:0.3.75")

    // DI
    implementation("io.insert-koin:koin-android:4.0.1")
    implementation("io.insert-koin:koin-androidx-compose:4.0.1")

    // Room
    implementation("androidx.room:room-runtime:2.6.1")
    implementation("androidx.room:room-ktx:2.6.1")
    ksp("androidx.room:room-compiler:2.6.1")

    // Baseline Profiles
    baselineProfile(project(":benchmark"))

    // Testing
    testImplementation("junit:junit:4.13.2")
    // Real org.json implementation for unit tests that exercise the schedule bridge protocol.
    testImplementation("org.json:json:20231013")
    testImplementation("com.squareup.okhttp3:mockwebserver:4.12.0")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.9.0")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.6.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2024.12.01"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
}

// Regenerates THIRD_PARTY_LICENSES/NOTICE-aggregate.txt by extracting embedded NOTICE files
// straight out of the resolved releaseRuntimeClasspath artifacts. AGP's resource merging keeps at
// most one arbitrarily-chosen copy of META-INF/NOTICE(.txt) in the final APK (pickFirst
// deduplication, not a per-artifact preservation guarantee), so the actual NOTICE text an
// artifact ships has to be read from the dependency archive itself, not from the built APK.
tasks.register("generateNoticeAggregate") {
    doLast {
        val noticeEntryNames =
            listOf("META-INF/NOTICE", "META-INF/NOTICE.txt", "META-INF/NOTICE.md", "NOTICE", "NOTICE.txt")
        val outputFile = repoRoot.resolve("THIRD_PARTY_LICENSES/NOTICE-aggregate.txt")
        val artifacts =
            configurations.getByName("releaseRuntimeClasspath").incoming.artifacts.artifacts
                .sortedBy { it.id.componentIdentifier.displayName }

        fun readNoticeFrom(zip: ZipFile): Pair<String, String>? {
            for (name in noticeEntryNames) {
                val entry = zip.getEntry(name) ?: continue
                return name to zip.getInputStream(entry).bufferedReader().use { reader -> reader.readText() }.trim()
            }
            return null
        }

        val sections = mutableListOf<String>()
        artifacts.forEach { artifact ->
            val file = artifact.file
            if (!file.name.endsWith(".jar") && !file.name.endsWith(".aar")) return@forEach
            val found = mutableListOf<Pair<String, String>>()
            ZipFile(file).use { outer ->
                readNoticeFrom(outer)?.let { found += it }
                // AARs nest their compiled classes in classes.jar; NOTICE can live at either level.
                outer.getEntry("classes.jar")?.let { classesEntry ->
                    val tempJar = File.createTempFile("classes", ".jar")
                    try {
                        outer.getInputStream(classesEntry).use { input -> tempJar.outputStream().use { out -> input.copyTo(out) } }
                        ZipFile(tempJar).use { inner -> readNoticeFrom(inner)?.let { found += it } }
                    } finally {
                        tempJar.delete()
                    }
                }
            }
            if (found.isNotEmpty()) {
                val (entryName, text) = found.first()
                sections +=
                    "==== ${artifact.id.componentIdentifier.displayName} ($entryName) ====\n$text\n"
            }
        }

        outputFile.parentFile.mkdirs()
        outputFile.writeText(
            "# Aggregated NOTICE files\n" +
                "# Generated by `./gradlew :app:generateNoticeAggregate` (see scripts/generate_notice_aggregate.sh) " +
                "from the resolved releaseRuntimeClasspath - do not hand-edit.\n" +
                "# Artifacts with no embedded NOTICE file are omitted; that is not a claim they have none.\n\n" +
                sections.joinToString("\n"),
        )
        println("Wrote ${sections.size} embedded NOTICE file(s) out of ${artifacts.size} artifacts to ${outputFile.path}")
    }
}
