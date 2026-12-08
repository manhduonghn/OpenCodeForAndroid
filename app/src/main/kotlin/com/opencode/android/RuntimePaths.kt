package com.opencode.android

/**
 * The one place that names a path in the app sandbox and the terms of the runtime contract.
 *
 * Before the rewrite every module read these from [OpenCodeBootstrap]. That turned the facade
 * into a dependency hub: `OpenCodeEnvironment`, [NativeRuntime], [GlibcRuntime], the settings and
 * the install-state file all depended on the bootstrap object and the bootstrap object depended
 * on them, so the packages could not be tested without an Android `Context`. [RuntimePaths] is
 * plain data with no imports, so any module may depend on it without a cycle.
 *
 * [OpenCodeBootstrap] still exposes the same names as aliases. Call sites that have not migrated
 * keep compiling; the aliases are inlined at compile time, so the public API does not change.
 */
internal object RuntimePaths {

    /** App-private Termux-like prefix, eg. `/data/data/com.opencode.android/files/usr`. */
    const val PREFIX = "/data/data/com.opencode.android/files/usr"

    /**
     * Root of the sandbox (`context.getApplicationInfo().dataDir`). It has exactly the same length
     * as the prefix that is baked into the Termux packages
     * (`/data/data/com.termux/files/usr`), which makes it possible to relocate compiled-in paths
     * in place: every byte is replaced one to one, so no offset moves.
     */
    const val DATA_DIR = "/data/data/com.opencode.android"

    /** Alias of [PREFIX]/glibc, target of the relocated loader search path. */
    const val GLIBC_ALIAS_DIR = "$DATA_DIR/glibc"

    /** Alias of [PREFIX]/etc, target of the relocated login profile of bash. */
    const val ETC_ALIAS_DIR = "$DATA_DIR/etc"

    /** App-private Termux-like home, eg. `/data/data/com.opencode.android/files/home`. */
    const val HOME = "/data/data/com.opencode.android/files/home"

    /** State directory of the installer. */
    const val OC_HOME = "$HOME/.opencode"

    /** Directory holding the installed OpenCode builds. */
    const val INSTALL_DIR = "$OC_HOME/installed"

    /** Directory holding the `opencode` symlink. */
    const val LINK_DIR = "$OC_HOME/bin"

    /** Symlink pointing to the currently installed binary. */
    const val LINK_PATH = "$LINK_DIR/opencode"

    /** Contains the version that is currently installed. */
    const val READY_MARKER_PATH = "$OC_HOME/.native-ready"

    /** Fixed bionic launcher that runs the installed OpenCode build through the glibc loader. */
    const val LAUNCHER_PATH = "$PREFIX/libexec/oc-launcher"

    /** Records which app build extracted the current OpenCode launcher. */
    const val LAUNCHER_MARKER_PATH = "$OC_HOME/.oc-launcher"

    /**
     * The `opencode-pty` helper that the web terminal spawns. It is built from pure C by this
     * project and shipped as a bionic asset, so it no longer depends on the version-specific
     * glibc executable embedded in a downloaded OpenCode CLI.
     */
    const val PTY_BIN_PATH = "$OC_HOME/bin/opencode-pty"

    /**
     * Directory below which the `opencode-pty` daemon creates its unix socket. It falls back to
     * `/tmp`, which does not exist on Android, so without this the daemon dies with EACCES and the
     * terminal never opens. The path must stay short: a unix socket path is limited to 107 bytes
     * and `<dir>/opencode-pty-<uid>/<32 hex>.sock` already uses 57 of them, so neither [OC_HOME]
     * nor `$PREFIX/tmp/opencode` fits.
     */
    const val PTY_SOCKET_DIR = "$PREFIX/run"

    /** Records which app build extracted the C terminal helper. */
    const val PTY_MARKER_PATH = "$OC_HOME/.terminal-runtime-c"

    /**
     * Directory in which OpenCode caches helper binaries that it downloads itself (`rg`, the pty
     * helper, …). It belongs to OpenCode, so the app only seeds entries it can provide in a form
     * that Android can execute.
     */
    const val OPENCODE_CACHE_BIN_DIR = "$HOME/.cache/opencode/bin"

    /**
     * Cached ripgrep of OpenCode. OpenCode downloads ripgrep 15.1.0 for `arm64-linux` here and
     * reuses the file on every start. That build is a glibc executable with
     * `PT_INTERP=/lib/ld-linux-aarch64.so.1`, a path that does not exist on Android, so the
     * built-in `grep`/`glob` tools fail with "ripgrep execution failed". The app replaces the
     * cache entry with a wrapper around the bionic ripgrep of the prefix.
     */
    const val RIPGREP_CACHE_PATH = "$OPENCODE_CACHE_BIN_DIR/rg"

    /**
     * Stable scratch directory, used while downloading and patching and exported as `TMPDIR`.
     * `$PREFIX/tmp` cannot be used for either: `pkg install` empties it.
     */
    const val TMP_DIR = "$OC_HOME/tmp"

    /** Directory holding the glibc loader shipped by `glibc-runner`. */
    const val GLIBC_LIB_DIR = "$PREFIX/glibc/lib"

    /**
     * Loader search path for the app's own glibc launches. It must match
     * `oc_library_path()` in native/common/oc_contract.h: prefix libraries first, then the glibc
     * runtime, so a patched Termux build wins over the distribution copy.
     */
    const val GLIBC_LIBRARY_PATH = "$PREFIX/lib:$GLIBC_LIB_DIR"

    /** Symlink to the currently installed OpenCode binary, `opencode`. */
    const val OPENCODE_BIN_PATH = "$PREFIX/bin/opencode"

    /** Symlink to [BRIDGE_PATH], `pkg`. */
    const val PKG_PATH = "$PREFIX/bin/pkg"

    /** Kotlin/Native executable behind `pkg`. */
    const val BRIDGE_PATH = "$PREFIX/libexec/oc-bridge"

    /** glibc preload library that maps the Termux roots into this prefix. */
    const val PATHMAP_PATH = "$PREFIX/lib/liboc-pathmap.so"

    /** Static helper that patches and starts downloaded programs. */
    const val GOPATCH_PATH = "$PREFIX/libexec/oc-gopatch"

    /** Entry point for downloaded programs, `oc-run`. */
    const val OCRUN_PATH = "$PREFIX/bin/oc-run"

    /** Records which app build extracted the current bridge. */
    const val BRIDGE_MARKER_PATH = "$OC_HOME/.cli-bridge"

    /** Records which app build extracted the native helpers (`oc-gopatch`, `liboc-pathmap.so`). */
    const val NATIVE_TOOLS_MARKER_PATH = "$OC_HOME/.native-tools"

    /** Environment snippet that the shell startup files of the runtime source. */
    const val ENV_SCRIPT_PATH = "$PREFIX/etc/opencode-env.sh"

    /**
     * Gradle user home. Gradle normally derives it from the JVM `user.home`, which the Termux JDK
     * resolves to the home of the Termux app. Exporting it explicitly keeps the build cache,
     * `gradle.properties` and the wrapper distribution inside this app's sandbox.
     */
    const val GRADLE_USER_HOME = "$HOME/.gradle"

    /** Managed file below [GRADLE_USER_HOME] that points AGP at the native `aapt2`. */
    const val GRADLE_PROPERTIES_PATH = "$GRADLE_USER_HOME/gradle.properties"

    /** Android user home used by the SDK command-line tools (`sdkmanager`, `avdmanager`). */
    const val ANDROID_USER_HOME = "$HOME/.android"

    /** Markers of the block that the app manages in [GRADLE_PROPERTIES_PATH]. */
    const val GRADLE_BLOCK_BEGIN = "# >>> OpenCode for Android Android SDK >>>"
    const val GRADLE_BLOCK_END = "# <<< OpenCode for Android Android SDK <<<"

    /** Password of the server, exported by the environment and used by the WebView. */
    const val SERVER_PASSWORD_PATH = "$OC_HOME/server-password"

    /** Installer script of older versions, removed on sight. */
    const val LEGACY_SETUP_SCRIPT_PATH = "$OC_HOME/setup.sh"

    /** DNS configuration of Termux. */
    const val RESOLV_CONF_PATH = "$PREFIX/etc/resolv.conf"

    /**
     * Configuration directory of the glibc runtime. libc reads `resolv.conf`, `hosts` and
     * `nsswitch.conf` from here (via the `<dataDir>/glibc` alias), which is where the resolver
     * configuration has to be written.
     */
    const val GLIBC_ETC_DIR = "$PREFIX/glibc/etc"

    /**
     * State of the prefix that the last full maintenance pass repaired. When the app, the APK,
     * the package marker and the package directories are unchanged, the next start only runs the
     * cheap pass instead of scanning bin/, lib/ and the node tree again.
     */
    const val MAINTENANCE_STAMP_PATH = "$OC_HOME/.maintenance"

    /**
     * Configuration file of the OpenSSL package. Termux installs it below `etc/tls`, because
     * the package also keeps its certificate store there. The compiled-in default still points
     * at `/data/data/com.termux/files/usr/etc/tls/openssl.cnf`, which belongs to the Termux app
     * and is unreadable here, so the variable has to be exported explicitly.
     */
    const val OPENSSL_CONF_PATH = "$PREFIX/etc/tls/openssl.cnf"

    /**
     * Provider modules of OpenSSL 3 (`legacy.so`, …). Like the configuration file, the compiled
     * default points into the Termux app, so a program that loads a provider other than the
     * built-in default one would fail with "module not found".
     */
    const val OPENSSL_MODULES_PATH = "$PREFIX/lib/ossl-modules"

    /** Engines of OpenSSL 3 (`capi.so`, …), also looked up in the unreadable Termux prefix. */
    const val OPENSSL_ENGINES_PATH = "$PREFIX/lib/engines-3"

    /**
     * CA bundle that every TLS stack of the runtime uses. It is seeded from the APK when the
     * `ca-certificates` package is missing or left a truncated file behind.
     */
    const val CA_BUNDLE_PATH = "$PREFIX/etc/tls/cert.pem"

    /** Mozilla CA bundle shipped in the APK, the asset that seeds [CA_BUNDLE_PATH]. */
    const val CA_BUNDLE_ASSET = "net/mozilla-ca-bundle.pem"

    /** Prefix that the Termux packages are built for, it has the same length as [DATA_DIR]. */
    const val PREFIX_TERMUX = "/data/data/com.termux/files/usr"

    /** Home directory that is baked into the Termux profile scripts. */
    const val HOME_TERMUX = "/data/data/com.termux/files/home"
}
