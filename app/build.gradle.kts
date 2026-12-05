plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

// The native PTY of the terminal needs the pinned NDK, and AGP fails configuration
// outright when an external native build is requested without it. Tooling runners
// that only trace Kotlin/Java (for example the default-setup CodeQL scan) therefore
// build without native code; real builds install the NDK and keep the terminal.
val pinnedNdk = "27.2.12479018"
val hasNdk: Boolean = run {
    val sdk = System.getenv("ANDROID_HOME")?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: System.getenv("ANDROID_SDK_ROOT")?.takeIf { it.isNotBlank() }?.let { File(it) }
        ?: rootProject.file("local.properties").takeIf { it.exists() }
            ?.readLines()?.firstOrNull { it.trim().startsWith("sdk.dir=") }
            ?.substringAfter("=")?.trim()?.let { File(it) }
        ?: return@run false
    sdk.resolve("ndk/$pinnedNdk").isDirectory
}

// pkg is a symlink to the Kotlin/Native executable. The module is built first and
// its two Android binaries are packaged as assets, so the APK contains no shell launcher at all.
val cliBridgeAssets = layout.buildDirectory.dir("generated/cliBridgeAssets")
val arm64BridgeDir = rootProject.file("cli-bridge/build/bin/androidNativeArm64/releaseExecutable")
val x64BridgeDir = rootProject.file("cli-bridge/build/bin/androidNativeX64/releaseExecutable")
val prepareCliBridgeAssets = tasks.register<Sync>("prepareCliBridgeAssets") {
    dependsOn(":cli-bridge:linkReleaseExecutableAndroidNativeArm64")
    dependsOn(":cli-bridge:linkReleaseExecutableAndroidNativeX64")
    into(cliBridgeAssets)
    // Copy the script-level paths into local values. A task action that reads a top-level property
    // captures the whole build script, which the configuration cache refuses to serialize.
    val arm64Dir = arm64BridgeDir
    val x64Dir = x64BridgeDir
    from(arm64Dir) {
        // .kexe on Linux/macOS hosts, .exe on Windows hosts.
        include("oc-bridge.kexe", "oc-bridge.exe")
        rename { "oc-bridge" }
        into("cli/arm64-v8a")
    }
    from(x64Dir) {
        include("oc-bridge.kexe", "oc-bridge.exe")
        rename { "oc-bridge" }
        into("cli/x86_64")
    }
    doFirst {
        listOf("arm64-v8a" to arm64Dir, "x86_64" to x64Dir).forEach { (abi, dir) ->
            val binary = File(dir, "oc-bridge.kexe").takeIf { it.isFile }
                ?: File(dir, "oc-bridge.exe")
            check(binary.isFile) { "The $abi oc-bridge executable was not built in $dir" }
        }
    }
}

android {
    namespace = "com.opencode.android"
    compileSdk = 37

    // The targetSdk 36 exec shim needs real files in nativeLibraryDir. AGP 8.1+
    // rejects android:extractNativeLibs in the source manifest, so request
    // extraction through the packaging DSL instead.
    packagingOptions {
        jniLibs {
            useLegacyPackaging = true
        }
    }

    if (hasNdk) {
        ndkVersion = pinnedNdk
        externalNativeBuild {
            cmake {
                path = file("src/main/cpp/CMakeLists.txt")
                version = "3.22.1"
            }
        }
    } else {
        logger.warn(
            "app: NDK $pinnedNdk not found, configuring without the native terminal " +
                "(libopencode_pty.so); the Terminal then reports that PTY support is missing."
        )
    }

    defaultConfig {
        applicationId = "com.opencode.android"
        minSdk = 26
        // The relocation of the Termux packages rewrites /data/data/com.termux/files/usr (31 bytes)
        // into /data/data/<applicationId> inside their binaries, which only works when both paths
        // have the same length: a longer id would break the resolver of the sandbox silently.
        val sandboxPath = "/data/data/$applicationId"
        require(sandboxPath.length == 31) {
            "applicationId '$applicationId' makes the sandbox path '$sandboxPath' " +
                "${sandboxPath.length} characters long, the relocation needs exactly 31"
        }
        // targetSdk 36 is supported by the bionic LD_PRELOAD exec shim in nativeLibraryDir:
        // prefix binaries run through /system/bin/linker64, glibc binaries through the APK's
        // relocated ld-linux copy, and static helpers/entry scripts live in nativeLibraryDir
        // (apk_data_file), which stays executable under W^X.
        targetSdk = 36
        versionCode = 35
        versionName = "1.0.34"

        if (hasNdk) {
            ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        }
    }

    signingConfigs {
        getByName("debug") {
            // A fixed debug key is committed so every build (local and CI) has the same
            // signature. Otherwise each CI run generates a new debug keystore and the APK
            // has to be uninstalled before it can be installed over the previous one.
            // This key is public and only used for debug builds.
            storeFile = rootProject.file("keystore/debug.keystore")
            storePassword = "android"
            keyAlias = "androiddebugkey"
            keyPassword = "android"
            storeType = "PKCS12"
        }
        create("release") {
            if (project.hasProperty("RELEASE_STORE_FILE")) {
                storeFile = file(project.property("RELEASE_STORE_FILE") as String)
                storePassword = project.property("RELEASE_STORE_PASSWORD") as String
                keyAlias = project.property("RELEASE_KEY_ALIAS") as String
                keyPassword = project.property("RELEASE_KEY_PASSWORD") as String
            }
        }
    }

    buildTypes {
        getByName("release") {
            // Use the committed debug key by default so CI/release builds work without
            // extra secrets and keep the same signature as debug installs.
            signingConfig = if (project.hasProperty("RELEASE_STORE_FILE")) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
        }
        getByName("debug") {
            isMinifyEnabled = false
            // Both build types are signed with the same key when one is provided, otherwise
            // Android refuses to install an update over the app that is already on the device.
            if (project.hasProperty("RELEASE_STORE_FILE")) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    // A build type that adds an applicationIdSuffix changes the sandbox path of the relocation.
    buildTypes.all {
        val suffix = applicationIdSuffix.orEmpty()
        if (suffix.isNotEmpty()) {
            val id = "${android.defaultConfig.applicationId}$suffix"
            require("/data/data/$id".length == 31) {
                "the applicationIdSuffix '$suffix' makes the sandbox path /data/data/$id " +
                    "incompatible with the relocation, which needs exactly 31 characters"
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    // The app is written in Kotlin only, the sources live in src/main/kotlin.
    sourceSets {
        getByName("main") {
            java.srcDirs("src/main/kotlin")
            assets.srcDir(cliBridgeAssets.get().asFile)
        }
        getByName("test") {
            java.srcDirs("src/test/kotlin")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    lint {
        // lintVitalAnalyzeRelease crashes inside lint's own JavaDoc parser
        // (NoSuchMethodError in JavaDocParser.parseDataItem while analyzing),
        // an AGP/lint bug, not a lint finding. Skip the release lint gate until
        // the toolchain bug is fixed.
        checkReleaseBuilds = false
    }
}

dependencies {
    implementation("androidx.activity:activity-ktx:1.12.4")
    implementation("androidx.appcompat:appcompat:1.7.1")
    implementation("androidx.lifecycle:lifecycle-viewmodel-ktx:2.9.4")
    // The native chat transcript; Material already pulls it in, but the explicit pin keeps the
    // row API stable across Material releases.
    implementation("androidx.recyclerview:recyclerview:1.4.0")
    // Material 3 (Material You) for the native screens, including dynamic color on Android 12+.
    implementation("com.google.android.material:material:1.14.0")
    // Document-start script: themes the OpenCode web UI before it paints, not after.
    implementation("androidx.webkit:webkit:1.18.0")
    implementation("org.apache.commons:commons-compress:1.28.0")
    implementation("org.tukaani:xz:1.12")

    // Pure JVM tests for the editor language registry, protocol, theme and the
    // encoding/atomic-save boundary. `org.json` replaces the mockable android.jar stub so
    // EditorSyntaxCheck's JSON parsing can run on the JVM.
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20231013")
}

// The asset merge tasks read the generated directory, make sure the two native binaries exist
// before any variant starts. preBuild is kept as an anchor so a task that does not merge assets
// still builds them.
tasks.matching { it.name == "preBuild" }.configureEach {
    dependsOn(prepareCliBridgeAssets)
}
tasks.matching { it.name.startsWith("merge") && it.name.endsWith("Assets") }.configureEach {
    dependsOn(prepareCliBridgeAssets)
}

// The native helpers are built by the CI "native" job and copied into
// app/src/main/assets/native before Gradle runs. A local build without them still
// works for the app shell (oc-run then starts downloaded programs unpatched), but the
// web terminal needs the app-built opencode-pty, so warn loudly instead of staying silent.
val checkNativeAssets = tasks.register("checkNativeAssets") {
    val nativeAssets = layout.projectDirectory.dir("src/main/assets/native")
    doLast {
        val incomplete = listOf("arm64-v8a", "x86_64").filter { abi ->
            val dir = nativeAssets.dir(abi).asFile
            !dir.resolve("liboc-pathmap.so").isFile ||
                !dir.resolve("oc-gopatch").isFile ||
                !dir.resolve("oc-launcher").isFile ||
                !dir.resolve("opencode-pty").isFile
        }
        if (incomplete.isNotEmpty()) {
            logger.warn(
                "WARNING: app/src/main/assets/native is missing helpers for " +
                    "${incomplete.joinToString()} " +
                    "(needs liboc-pathmap.so, oc-gopatch, oc-launcher, opencode-pty). " +
                    "OpenCode updates/downgrades may be fragile and the web terminal will not start " +
                    "without them. Run the Native helpers workflow and copy its native-assets " +
                    "artifact into that directory."
            )
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(checkNativeAssets) }

// The W^X shim, the relocated glibc loader and the helpers that Java/glibc processes start
// directly must be executable native libraries, not app-data assets. CI downloads them into
// src/main/jniLibs; a local build without them can still compile but will not run on API 29+.
val checkNativeLibraries = tasks.register("checkNativeLibraries") {
    val nativeLibraries = layout.projectDirectory.dir("src/main/jniLibs")
    doLast {
        val required = listOf(
            "liboc_exec.so",     // bionic exec shim (LD_PRELOAD)
            "liboc_ld.so",       // relocated glibc loader
            "liboc_gopatch.so",  // static Go patcher (ET_EXEC, linker64 cannot load it)
            "liboc_pty.so",      // bionic terminal daemon spawned by the server
            "liboc_ocrun.so",    // bionic PIE that exports the shim and calls the patcher
            "liboc_rg.so",       // ripgrep cache wrapper for the glibc server
        )
        val incomplete = listOf("arm64-v8a", "x86_64").filter { abi ->
            val dir = nativeLibraries.dir(abi).asFile
            required.any { !dir.resolve(it).isFile }
        }
        if (incomplete.isNotEmpty()) {
            logger.warn(
                "WARNING: app/src/main/jniLibs is missing W^X native libraries for " +
                    "${incomplete.joinToString()} (needs ${required.joinToString()}). " +
                    "The app will build, but targetSdk 36 needs these files to execute programs " +
                    "from its prefix. Download the native-libraries artifact from the Native " +
                    "helpers workflow."
            )
        }
    }
}
tasks.matching { it.name == "preBuild" }.configureEach { dependsOn(checkNativeLibraries) }

// The Java sources are gone, but AGP still compares both toolchains: the Kotlin JVM target has to
// match compileOptions above or the build fails with "Inconsistent JVM Target Compatibility".
kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}
