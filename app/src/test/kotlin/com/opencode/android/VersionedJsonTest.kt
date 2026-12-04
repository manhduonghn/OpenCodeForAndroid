package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The JSON preferences of the settings screen must stay readable after the wrapper was added and
 * must never misread a value written by a newer build.
 */
class VersionedJsonTest {

    @Test
    fun `object round trip`() {
        val value = JSONObject().put("owner/repo", "/home/owner/repo")
        val decoded = VersionedJson.decodeObject(VersionedJson.encodeObject(value))
        assertEquals("/home/owner/repo", decoded.optString("owner/repo"))
        assertEquals(1, decoded.length())
    }

    @Test
    fun `legacy bare object is still readable`() {
        val decoded = VersionedJson.decodeObject("""{"owner/repo":"/sdcard/repo"}""")
        assertEquals("/sdcard/repo", decoded.optString("owner/repo"))
    }

    @Test
    fun `array round trip`() {
        val value = JSONArray().put("/a.kt").put("/b.kt")
        val decoded = VersionedJson.decodeArray(VersionedJson.encodeArray(value))
        assertEquals(2, decoded.length())
        assertEquals("/b.kt", decoded.optString(1))
    }

    @Test
    fun `legacy bare array is still readable`() {
        val decoded = VersionedJson.decodeArray("""["/a.kt","/b.kt"]""")
        assertEquals(2, decoded.length())
        assertEquals("/a.kt", decoded.optString(0))
    }

    @Test
    fun `a newer schema is ignored instead of misread`() {
        val future = """{"schemaVersion":9,"data":{"owner/repo":"/new/format"}}"""
        assertEquals(0, VersionedJson.decodeObject(future).length())
        assertEquals(0, VersionedJson.decodeArray(future).length())
    }

    @Test
    fun `malformed values decode to empty containers`() {
        assertEquals(0, VersionedJson.decodeObject("not json").length())
        assertEquals(0, VersionedJson.decodeArray("{").length())
        assertEquals(0, VersionedJson.decodeObject(null).length())
    }

    @Test
    fun `encoded object carries the schema version`() {
        val raw = VersionedJson.encodeObject(JSONObject().put("a", "b"))
        val wrapper = JSONObject(raw)
        assertEquals(VersionedJson.SCHEMA_VERSION, wrapper.optInt("schemaVersion"))
        assertTrue(wrapper.has("data"))
        assertFalse(wrapper.has("a"))
    }
}
