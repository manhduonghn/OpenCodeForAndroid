package com.opencode.android

/** Shared runtime constants that are not paths and not contract fields. */
internal object RuntimeConfig {
    const val LOG_TAG = "OpenCodeBootstrap"

    /** Bumped when the bridge binary has to be extracted again, even for the same app build. */
    const val BRIDGE_VERSION = 1

    /** Bumped when the OpenCode launcher has to be extracted again. */
    const val LAUNCHER_VERSION = 1

    /** First line of the profile this app writes, a profile without it is left alone. */
    const val PROFILE_MARKER =
        "# Managed by the OpenCode for Android app. opencode-profile-version: 2"

    /** Markers of the block that hooks the package environment into etc/bash.bashrc. */
    const val BASHRC_BLOCK_BEGIN = "# >>> OpenCode for Android package environment >>>"
    const val BASHRC_BLOCK_END = "# <<< OpenCode for Android package environment <<<"

    const val HTTP_CONNECT_TIMEOUT_MS = 20_000L
    const val HTTP_READ_TIMEOUT_MS = 60_000L
    const val VERIFY_TIMEOUT_MS = 90_000L
    const val PROCESS_POLL_INTERVAL_MS = 100L

    /** Maximum number of characters of a single command output kept in memory. */
    const val MAX_OUTPUT_CHARS = 256 * 1024

    /** Maximum length of the detail part of a notification. */
    const val MAX_DETAIL_CHARS = 900

    /** Bumped when the maintenance stamp has to be invalidated for a new app build. */
    const val MAINTENANCE_VERSION = 1

    /**
     * SHA-256 of [RuntimePaths.CA_BUNDLE_ASSET]. The asset is verified before it is
     * materialized, so a broken APK cannot silently install a corrupt trust store.
     */
    const val CA_BUNDLE_SHA256 =
        "796f1389bfea13c0ed78f663b765baaff54a508e5483786bd6ece73c5e3e3cbe"

    /** A real bundle is ~200 KB; anything below this is the truncated file seen after a crash. */
    const val MIN_CA_BUNDLE_SIZE = 1024L

    /** Notification channel used for the progress and the result of an installation. */
    const val NOTIFICATION_CHANNEL_ID = "opencode_notification_channel"
    const val NOTIFICATION_CHANNEL_NAME = "OpenCode"
    const val NOTIFICATION_ID = 1338

    /**
     * Termux packages that are extracted into the app-private prefix before OpenCode is
     * downloaded. The GNU text tools and ripgrep are included because Android's toybox
     * copies reject common GNU syntax and OpenCode's built-in tools need a bionic ripgrep.
     */
    val CORE_PACKAGES = listOf(
        "bash", "coreutils", "openssl", "ca-certificates", "glibc",
        "grep", "sed", "gawk", "findutils", "diffutils", "ripgrep",
    )

    val VERSION_OUTPUT_PATTERN = Regex("(?s).*\\d+\\.\\d+.*")
}
