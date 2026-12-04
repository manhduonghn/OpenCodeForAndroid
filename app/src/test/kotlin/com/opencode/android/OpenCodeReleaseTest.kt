package com.opencode.android

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The installer and the update screen both read the release metadata through [OpenCodeRelease].
 * These cases pin the small parser that turns a registry payload into a version, because a silent
 * change there would make the UI offer a version the installer can never download.
 */
class OpenCodeReleaseTest {

    @Test
    fun `extractVersion reads the version field`() {
        val payload = """{"name":"@opencode/cli-linux-arm64","version":"2.4.1","dist":{}}"""
        assertEquals("2.4.1", OpenCodeRelease.extractVersion(payload))
    }

    @Test
    fun `extractVersion tolerates whitespace around the separator`() {
        assertEquals("1.0.0", OpenCodeRelease.extractVersion("""{ "version" : "1.0.0" }"""))
    }

    @Test
    fun `extractVersion returns null without a version field`() {
        assertNull(OpenCodeRelease.extractVersion("""{"name":"@opencode/cli-linux-arm64"}"""))
    }

    @Test
    fun `extractVersion returns null for a missing body`() {
        assertNull(OpenCodeRelease.extractVersion(null))
    }

    @Test
    fun `both published scopes are tried`() {
        assertEquals(
            listOf("@opencode/cli-linux-", "@opencode-ai/cli-linux-"),
            OpenCodeRelease.PACKAGE_PREFIXES.toList(),
        )
    }
}
