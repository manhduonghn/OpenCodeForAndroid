package com.opencode.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.NetworkCapabilities
import android.os.Build
import android.system.Os
import android.util.Log
import java.io.File
import java.io.IOException
import java.net.Inet6Address
import java.net.NetworkInterface
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom

/** Package environment, resolver, certs, and contract inputs for the app-private prefix. */
internal object OpenCodeEnvironment {

    private const val TAG = OpenCodeBootstrap.LOG_TAG
    private val PUBLIC_DNS_SERVERS = listOf("1.1.1.1", "8.8.8.8")
    private const val MAX_RESOLV_SERVERS = 3

    fun refreshResolvConf(context: Context?) {
        val content = buildResolvConf(context)
        if (content == null) return
        for (path in listOf(OpenCodeBootstrap.RESOLV_CONF_PATH, "${OpenCodeBootstrap.GLIBC_ETC_DIR}/resolv.conf")) {
            val file = File(path)
            if (file.parentFile?.isDirectory != true) continue
            if (OpenCodeFiles.readTextQuietly(file) == content) continue
            try {
                OpenCodeFiles.writeTextAtomically(file.canonicalFile, content)
            } catch (e: IOException) {
                Log.w(OpenCodeBootstrap.LOG_TAG, "Could not write $path", e)
            }
        }
        val nameservers = content.lineSequence().filter { it.startsWith("nameserver") }.joinToString()
        Log.i(OpenCodeBootstrap.LOG_TAG, "Resolver configuration: $nameservers")
    }

    private fun buildResolvConf(context: Context?): String? {
        val prefixReady = File(OpenCodeBootstrap.RESOLV_CONF_PATH).parentFile?.isDirectory == true ||
            File(OpenCodeBootstrap.GLIBC_ETC_DIR).isDirectory
        if (!prefixReady) return null
        val servers = selectResolvServers(context)
        return buildString {
            servers.forEach { append("nameserver ").append(it).append('\n') }
            append("options timeout:1 attempts:1\n")
        }
    }

    private fun selectResolvServers(context: Context?): List<String> {
        val network4 = ArrayList<String>()
        val network6 = ArrayList<String>()
        if (context != null) {
            try {
                val manager = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                val network = manager?.activeNetwork
                val properties = if (network == null) null else manager.getLinkProperties(network)
                properties?.dnsServers?.forEach { address ->
                    if (address.isAnyLocalAddress || address.isLinkLocalAddress || address.isMulticastAddress) return@forEach
                    val host = address.hostAddress?.substringBefore('%')
                    if (host.isNullOrEmpty()) return@forEach
                    val target = if (address is Inet6Address) network6 else network4
                    if (host !in target) target.add(host)
                }
            } catch (e: Exception) {
                Log.w(OpenCodeBootstrap.LOG_TAG, "Could not read the DNS servers of the active network", e)
            }
        }
        val servers = ArrayList<String>()
        network4.take(MAX_RESOLV_SERVERS).forEach { if (servers.size < MAX_RESOLV_SERVERS) servers.add(it) }
        if (servers.size < MAX_RESOLV_SERVERS && network6.isNotEmpty() && hasGlobalIpv6Address()) {
            network6.take(MAX_RESOLV_SERVERS - servers.size).forEach { servers.add(it) }
        }
        if (servers.isEmpty()) {
            PUBLIC_DNS_SERVERS.forEach {
                if (servers.size < MAX_RESOLV_SERVERS && it !in servers) servers.add(it)
            }
        }
        return servers
    }

    private fun hasGlobalIpv6Address(): Boolean {
        try {
            val interfaces = NetworkInterface.getNetworkInterfaces() ?: return false
            while (interfaces.hasMoreElements()) {
                val nic = interfaces.nextElement()
                if (!nic.isUp) continue
                val addresses = nic.inetAddresses
                while (addresses.hasMoreElements()) {
                    val address = addresses.nextElement()
                    if (address is Inet6Address && address.isGlobalIpv6Address()) return true
                }
            }
        } catch (e: Exception) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not inspect the IPv6 addresses of this device", e)
        }
        return false
    }

    private fun Inet6Address.isGlobalIpv6Address(): Boolean =
        !isAnyLocalAddress && !isLoopbackAddress && !isLinkLocalAddress && !isSiteLocalAddress &&
            !isMulticastAddress

    fun ensurePackageEnvironment(context: Context? = null) {
        writePackageEnvironment(context)
    }

    /**
     * Write `etc/opencode-env.sh` and hook it into the shell startup files. The profile is only
     * replaced when this app wrote it or when it still points at the Termux app; a profile edited
     * by the user is left untouched.
     */
    private fun writePackageEnvironment(context: Context?) {
        val etc = File(OpenCodeBootstrap.PREFIX, "etc")
        if (!etc.isDirectory && !etc.mkdirs()) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not create $etc")
            return
        }
        // Seed the trust store and the git config first: the contract reads both files when it
        // renders the environment script, so it must see the state the shells will run with.
        ensureCaBundle(context)
        writeGitConfig()
        val contract = RuntimeEnv.build(runtimeInputs(context = context))
        OpenCodeFiles.writeTextIfChanged(File(OpenCodeBootstrap.ENV_SCRIPT_PATH), RuntimeShellScript.render(contract))
        ensureExecWrappers(contract)
        ensureGradleProperties()
        ensureLoginProfile()
        hookBashrc()
    }

    /**
     * Materialise the PATH wrappers without waiting for a shell to source the generated script.
     * Go programs spawn from the server process, which never sources a profile, and their raw
     * execve() calls must already see `$OpenCodeBootstrap.PREFIX/libexec/oc-bin` populated.
     */
    private fun ensureExecWrappers(contract: RuntimeContract) {
        val wrapper = contract.execWrapperBin?.let { File(it) }?.takeIf { it.isFile && it.canExecute() }
            ?: return
        val dir = File(contract.execWrapperDir)
        if (!dir.isDirectory && !dir.mkdirs()) return
        val bin = File(contract.prefix, "bin")
        val executables = bin.listFiles()?.filter { it.isFile && it.canExecute() } ?: return
        for (executable in executables) {
            val name = executable.name
            if (name == "oc-run" || name == "rg" || name.startsWith("liboc_")) continue
            val link = File(dir, name)
            if (Files.isSymbolicLink(link.toPath())) {
                val target = try {
                    Files.readSymbolicLink(link.toPath())
                } catch (e: IOException) {
                    null
                }
                if (target == wrapper.toPath()) continue
                try {
                    Files.deleteIfExists(link.toPath())
                } catch (e: IOException) {
                    continue
                }
            } else if (link.exists()) {
                // A real file placed here by the user wins over the generated wrapper.
                continue
            }
            try {
                Files.createSymbolicLink(link.toPath(), wrapper.toPath())
            } catch (e: IOException) {
                Log.w(OpenCodeBootstrap.LOG_TAG, "Could not create exec wrapper $link: ${e.message}")
            }
        }
        try {
            File(dir, ".stamp").writeText("")
        } catch (e: IOException) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not stamp exec wrapper dir: ${e.message}")
        }
    }

    /**
     * Point the Android Gradle Plugin at the native `aapt2` of this prefix.
     *
     * AGP downloads its own `aapt2` from Maven, and that artifact is an x86_64 glibc executable
     * even on an ARM64 device. The Termux package installs a real AArch64 build as
     * `$OpenCodeBootstrap.PREFIX/bin/aapt2`; the project property below is the supported way to select it without
     * patching every project. The property lives in the Gradle user home instead of a project so
     * it applies to any Android project the user builds in this sandbox.
     *
     * A value that the user already wrote is left alone, and the block is removed again when
     * `aapt2` is not installed.
     */
    private fun ensureGradleProperties() {
        val file = File(OpenCodeBootstrap.GRADLE_PROPERTIES_PATH)
        val current = OpenCodeFiles.readTextQuietly(file)
        val hasBlock = current.contains(OpenCodeBootstrap.GRADLE_BLOCK_BEGIN)
        val aapt2 = File(OpenCodeBootstrap.PREFIX, "bin/aapt2").takeIf { it.isFile && it.canExecute() }
        // Nothing to add and no managed block to remove: leave a user file byte for byte alone.
        if (!hasBlock && aapt2 == null) return

        val base = stripManagedBlock(current).trimEnd()
        val hasUserValue = base.lineSequence().any { line ->
            val trimmed = line.trim()
            !trimmed.startsWith("#") &&
                trimmed.substringBefore('=').trim() == "android.aapt2FromMavenOverride"
        }
        val block = if (aapt2 != null && !hasUserValue) {
            buildString {
                append(OpenCodeBootstrap.GRADLE_BLOCK_BEGIN).append('\n')
                append("# The Maven artifact is x86_64 and cannot run on this device.\n")
                append("android.aapt2FromMavenOverride=").append(aapt2.absolutePath).append('\n')
                append(OpenCodeBootstrap.GRADLE_BLOCK_END).append('\n')
            }
        } else {
            null
        }

        val updated = buildString {
            append(base)
            if (block != null) {
                if (isNotEmpty()) append("\n\n")
                append(block)
            } else if (isNotEmpty()) {
                append('\n')
            }
        }
        if (updated != current) OpenCodeFiles.writeTextQuietly(file, updated)
    }

    /** Remove the block between the Gradle markers, leaving the rest of the file untouched. */
    private fun stripManagedBlock(text: String): String {
        val start = text.indexOf(OpenCodeBootstrap.GRADLE_BLOCK_BEGIN)
        if (start < 0) return text
        val end = text.indexOf(OpenCodeBootstrap.GRADLE_BLOCK_END, start)
        if (end < 0) return text.substring(0, start)
        return text.substring(0, start) + text.substring(end + OpenCodeBootstrap.GRADLE_BLOCK_END.length)
    }

    /**
     * Materialize the Mozilla bundle of the APK into `etc/tls/cert.pem` when the prefix has no
     * usable bundle. This keeps every HTTPS request working on the first start, even when the
     * `ca-certificates` package has not been downloaded yet or a crash left a truncated file
     * behind.
     *
     * An existing bundle is kept when it is complete. The `ca-certificates` package ships a newer
     * Mozilla snapshot than the APK, so its file must not be replaced just because the hashes
     * differ; the SHA-256 of the asset is only used to validate what is about to be written and to
     * make writing it idempotent.
     */
    internal fun ensureCaBundle(context: Context?) {
        val target = File(OpenCodeBootstrap.CA_BUNDLE_PATH)
        if (isUsableCaBundle(target)) return

        val assets = context?.assets ?: return
        val data = try {
            assets.open(OpenCodeBootstrap.CA_BUNDLE_ASSET).use { it.readBytes() }
        } catch (e: Exception) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not read $OpenCodeBootstrap.CA_BUNDLE_ASSET from the APK", e)
            return
        }
        val digest = try {
            toHex(MessageDigest.getInstance("SHA-256").digest(data))
        } catch (e: Exception) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not hash $OpenCodeBootstrap.CA_BUNDLE_ASSET", e)
            return
        }
        if (digest != OpenCodeBootstrap.CA_BUNDLE_SHA256) {
            Log.e(OpenCodeBootstrap.LOG_TAG, "The CA bundle asset does not match its SHA-256, ignoring it.")
            return
        }

        val parent = target.parentFile ?: return
        if (!parent.isDirectory && !parent.mkdirs()) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not create the directory $parent")
            return
        }
        var temp: File? = null
        try {
            val created = File.createTempFile("cert", ".pem", parent)
            temp = created
            java.io.FileOutputStream(created).use { output ->
                output.write(data)
                output.fd.sync()
            }
            try {
                Os.chmod(created.absolutePath, OpenCodeFiles.MODE_644)
            } catch (e: Exception) {
                // The prefix is private to the app; the mode is not critical.
            }
            if (!created.renameTo(target)) {
                // Some file systems refuse a rename over an existing file.
                OpenCodeFiles.deleteQuietly(target)
                if (!created.renameTo(target)) {
                    throw IOException("Could not replace $target")
                }
            }
            temp = null
            Log.i(OpenCodeBootstrap.LOG_TAG, "Installed the CA bundle of the app at $target")
        } catch (e: Exception) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not install the CA bundle", e)
        } finally {
            temp?.let { OpenCodeFiles.deleteQuietly(it) }
        }
    }

    private fun toHex(bytes: ByteArray): String {
        val hex = CharArray(bytes.size * 2)
        val digits = "0123456789abcdef"
        for (i in bytes.indices) {
            val value = bytes[i].toInt() and 0xff
            hex[i * 2] = digits[value ushr 4]
            hex[i * 2 + 1] = digits[value and 0x0f]
        }
        return String(hex)
    }

    /** True when [file] is a complete PEM bundle, not a missing or truncated file. */
    private fun isUsableCaBundle(file: File): Boolean {
        if (!file.isFile || file.length() < OpenCodeBootstrap.MIN_CA_BUNDLE_SIZE) return false
        return try {
            val text = file.readText(Charsets.US_ASCII)
            text.contains("-----BEGIN CERTIFICATE-----") &&
                text.contains("-----END CERTIFICATE-----")
        } catch (e: Exception) {
            Log.w(OpenCodeBootstrap.LOG_TAG, "Could not read $file", e)
            false
        }
    }

    /**
     * Write `etc/gitconfig` with the CA bundle of this prefix. Termux's libcurl was built with
     * `/data/data/com.termux/files/usr/etc/tls/cert.pem` as its default CA file, a path that does
     * not exist inside this app, and OpenSSL ignores `SSL_CERT_FILE` when curl passes that
     * explicit file. `http.sslCAInfo` makes git hand our bundle to libcurl instead, for the app's
     * clone as well as for a clone from the terminal.
     */
    private fun writeGitConfig() {
        val cert = File(OpenCodeBootstrap.CA_BUNDLE_PATH)
        if (!cert.isFile) return
        val text = buildString {
            append("# Managed by the OpenCode for Android app.\n")
            append("[http]\n")
            append("\tsslCAInfo = ").append(cert.absolutePath).append('\n')
        }
        OpenCodeFiles.writeTextIfChanged(File(OpenCodeBootstrap.PREFIX, "etc/gitconfig"), text)
    }

    /** Newest `lib/jvm/java-<version>-openjdk` of the prefix, or null when no JDK is installed. */
    fun javaHome(): String? = jdkHome()?.absolutePath

    /**
     * The Android/filesystem half of [RuntimeInputs]. This is the only adapter that resolves the
     * sandbox paths: the service builds the server contract from it and the generated shell script
     * renders from the same result, so the two layers cannot drift apart.
     */
    fun runtimeInputs(
        port: Int = RuntimeContract.DEFAULT_PORT,
        apkStamp: String = "",
        packagesStamp: String = "",
        nativeStamp: String = "",
        context: Context? = null,
        /**
         * False for commands that prepare the helper itself: calling [OpenCodeBootstrap.ensureTerminalRuntime] there
         * would recurse into [runCommand]. The already installed path is enough for those inputs.
         */
        resolvePty: Boolean = true,
    ): RuntimeInputs = RuntimeInputs(
        abi = OpenCodeBootstrap.getOpenCodeArch().orEmpty(),
        prefix = OpenCodeBootstrap.PREFIX,
        home = OpenCodeBootstrap.HOME,
        ocHome = OpenCodeBootstrap.OC_HOME,
        port = port,
        binaryPath = installedBinary()?.absolutePath.orEmpty(),
        // The prefix loader is app_data_file and cannot be exec'd with targetSdk 36.
        // The relocated copy in OpenCodeBootstrap.nativeLibraryDir is apk_data_file and stays executable.
        loader = OpenCodeBootstrap.nativeGlibcLoader(context) ?: OpenCodeBootstrap.findGlibcLoader().orEmpty(),
        preload = File(OpenCodeBootstrap.PATHMAP_PATH).takeIf { it.isFile }?.absolutePath,
        glibcLibDir = OpenCodeBootstrap.GLIBC_LIB_DIR,
        nativeLibraryDir = OpenCodeBootstrap.nativeLibraryDir(context).orEmpty(),
        execShim = OpenCodeBootstrap.execShim(context),
        execWrapperBin = OpenCodeBootstrap.nativeOcRun(context),
        ptyBin = if (resolvePty) OpenCodeBootstrap.ensureTerminalRuntime(context) else OpenCodeBootstrap.terminalRuntimePath(context),
        ptySocketDir = OpenCodeBootstrap.PTY_SOCKET_DIR,
        javaHome = javaHome(),
        javaToolOptions = javaToolOptions(),
        gradleUserHome = OpenCodeBootstrap.GRADLE_USER_HOME,
        androidUserHome = OpenCodeBootstrap.ANDROID_USER_HOME,
        androidSdkHome = androidSdkHome(),
        bashPath = File(OpenCodeBootstrap.PREFIX, "bin/bash").takeIf { it.isFile }?.absolutePath,
        envScriptPath = OpenCodeBootstrap.ENV_SCRIPT_PATH,
        caBundlePath = File(OpenCodeBootstrap.CA_BUNDLE_PATH).takeIf { it.isFile }?.absolutePath,
        opensslConfPath = File(OpenCodeBootstrap.OPENSSL_CONF_PATH).takeIf { it.isFile }?.absolutePath,
        opensslModulesPath = File(OpenCodeBootstrap.OPENSSL_MODULES_PATH).takeIf { it.isDirectory }?.absolutePath,
        opensslEnginesPath = File(OpenCodeBootstrap.OPENSSL_ENGINES_PATH).takeIf { it.isDirectory }?.absolutePath,
        gitExecPath = File(OpenCodeBootstrap.PREFIX, "libexec/git-core").takeIf { it.isDirectory }?.absolutePath,
        gitTemplateDir = File(OpenCodeBootstrap.PREFIX, "share/git-core/templates").takeIf { it.isDirectory }?.absolutePath,
        gitSystemConfigPath = File(OpenCodeBootstrap.PREFIX, "etc/gitconfig").takeIf { it.isFile }?.absolutePath,
        apkStamp = apkStamp,
        packagesStamp = packagesStamp,
        nativeStamp = nativeStamp,
    )

    /**
     * Contract inputs for commands the JVM starts directly. They must not install the PTY helper:
     * the helper installer itself calls [runCommand], so resolving it here would recurse forever.
     */
    internal fun commandInputs(context: Context? = null): RuntimeInputs =
        runtimeInputs(context = context, resolvePty = false)

    /** The installed OpenCode binary, following the version symlink when one exists. */
    fun installedBinary(): File? {
        val link = File(OpenCodeBootstrap.LINK_PATH)
        if (!link.exists()) {
            return File(OpenCodeBootstrap.INSTALL_DIR).listFiles()
                ?.firstOrNull { it.isFile && it.name.startsWith("opencode-v") }
        }
        return OpenCodeBootstrap.resolveLink(link)
    }

    /**
     * Options that every JVM in this sandbox needs.
     *
     * The Termux JDK derives `user.home` from the compile time Termux home, so Gradle writes its
     * metrics below `/data/data/com.termux`, which belongs to the other app, and Robolectric
     * cannot create its download lock. `java.io.tmpdir` is pointed at the prefix because Android
     * has no `/tmp`. Robolectric's Conscrypt provider is only published for x86_64, so its JNI
     * lookup fails on an ARM64 device; disabling that provider is the documented workaround.
     *
     * Options that are already present (for example from the user's shell) are kept unchanged.
     */
    fun javaToolOptions(): String {
        val configured = try {
            System.getenv("JAVA_TOOL_OPTIONS").orEmpty().trim()
        } catch (e: Exception) {
            ""
        }
        val defaults = listOf(
            "-Duser.home=$OpenCodeBootstrap.HOME",
            "-Djava.io.tmpdir=$OpenCodeBootstrap.PREFIX/tmp",
            "-Drobolectric.conscryptMode=OFF",
        )
        val missing = defaults.filterNot { option ->
            configured.contains(option.substringBefore('=') + "=")
        }
        return (missing + listOfNotNull(configured.takeIf { it.isNotEmpty() })).joinToString(" ")
    }

    /**
     * Android SDK directories below the sandbox that this app knows about, most specific first.
     * The environment script checks the same locations, so a shell and the app agree on the SDK
     * that `sdkmanager`, Gradle and `pkg repair` use.
     */
    fun androidSdkRoots(): List<File> {
        val candidates = LinkedHashSet<File>()
        for (name in listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")) {
            try {
                System.getenv(name)?.trim()?.takeIf { it.isNotEmpty() }?.let { candidates.add(File(it)) }
            } catch (e: Exception) {
                // A restricted environment is not a reason to skip the fixed locations below.
            }
        }
        for (relative in listOf("Android/Sdk", "android-sdk", "Android/sdk", "sdk")) {
            candidates.add(File(OpenCodeBootstrap.HOME, relative))
        }
        candidates.add(File(OpenCodeBootstrap.PREFIX, "opt/android-sdk"))
        candidates.add(File(OpenCodeBootstrap.PREFIX, "share/android-sdk"))
        return candidates.filter { isAndroidSdk(it) }
    }

    /** First usable Android SDK of [androidSdkRoots], or null. */
    fun androidSdkHome(): File? = androidSdkRoots().firstOrNull()

    private fun isAndroidSdk(dir: File): Boolean =
        File(dir, "cmdline-tools").isDirectory ||
            File(dir, "platform-tools").isDirectory ||
            File(dir, "build-tools").isDirectory

    /**
     * Newest `lib/jvm/java-<version>-openjdk` of the prefix, or null when no JDK is installed.
     * Kept in sync with the symlink logic of [OpenCodePackages].
     */
    private fun jdkHome(): File? =
        File(OpenCodeBootstrap.PREFIX, "lib/jvm").listFiles()
            ?.filter {
                it.isDirectory &&
                    it.name.startsWith("java-") &&
                    it.name.endsWith("-openjdk") &&
                    File(it, "bin/java").isFile
            }
            ?.maxByOrNull {
                it.name.removePrefix("java-").substringBefore('-').toIntOrNull() ?: 0
            }

    /** Write the managed login profile, unless the user replaced it with one of their own. */
    private fun ensureLoginProfile() {
        val profile = File("$OpenCodeBootstrap.PREFIX/etc/profile")
        val current = OpenCodeFiles.readTextQuietly(profile)
        val foreign = current.contains(OpenCodeBootstrap.PREFIX_TERMUX) || current.contains(OpenCodeBootstrap.HOME_TERMUX)
        val ours = current.contains("Managed by the OpenCode for Android app.")
        // A profile without our marker and without Termux paths belongs to the user.
        if (profile.isFile && !foreign && !ours) return

        val content = buildString {
            append(OpenCodeBootstrap.PROFILE_MARKER).append('\n')
            append("export OpenCodeBootstrap.HOME=\"\${OpenCodeBootstrap.HOME:-").append(OpenCodeBootstrap.HOME).append("}\"\n")
            append("export OpenCodeBootstrap.PREFIX=\"\${OpenCodeBootstrap.PREFIX:-").append(OpenCodeBootstrap.PREFIX).append("}\"\n")
            append("export SHELL=\"\${SHELL:-\$OpenCodeBootstrap.PREFIX/bin/bash}\"\n")
            append("export PATH=\"\$OpenCodeBootstrap.PREFIX/bin:/system/bin\"\n")
            append("export TMPDIR=\"\${TMPDIR:-\$OpenCodeBootstrap.PREFIX/tmp}\"\n")
            append("export TERM=\"\${TERM:-xterm-256color}\"\n")
            append("export LANG=\"\${LANG:-C.UTF-8}\"\n")
            append("if [ -r \"\$OpenCodeBootstrap.PREFIX/etc/opencode-env.sh\" ]; then . \"\$OpenCodeBootstrap.PREFIX/etc/opencode-env.sh\"; fi\n")
            append("if [ -r \"\$OpenCodeBootstrap.HOME/.bashrc\" ]; then . \"\$OpenCodeBootstrap.HOME/.bashrc\"; fi\n")
        }
        if (content != current) OpenCodeFiles.writeTextQuietly(profile, content)
    }

    /**
     * Hook the package environment into etc/bash.bashrc, which the interactive non-login shells of
     * the terminal read. The block of an older app version is replaced, anything the user added
     * above it is kept.
     */
    private fun hookBashrc() {
        val bashrc = File("$OpenCodeBootstrap.PREFIX/etc/bash.bashrc")
        if (!bashrc.isFile) return

        val current = OpenCodeFiles.readTextQuietly(bashrc)
        val start = current.indexOf(OpenCodeBootstrap.BASHRC_BLOCK_BEGIN)
        var base = if (start >= 0) current.substring(0, start) else current
        // Trim the trailing whitespace of the package file so the block starts on a clean line.
        while (base.endsWith("\n") || base.endsWith("\r") || base.endsWith(" ")) {
            base = base.dropLast(1)
        }

        val updated = buildString {
            append(base)
            if (isNotEmpty()) append("\n\n")
            append(OpenCodeBootstrap.BASHRC_BLOCK_BEGIN).append('\n')
            append("if [ -r \"").append(OpenCodeBootstrap.ENV_SCRIPT_PATH).append("\" ]; then\n")
            append("  . \"").append(OpenCodeBootstrap.ENV_SCRIPT_PATH).append("\"\n")
            append("fi\n")
            append(OpenCodeBootstrap.BASHRC_BLOCK_END).append('\n')
        }
        if (updated != current) OpenCodeFiles.writeTextQuietly(bashrc, updated)
    }

}
