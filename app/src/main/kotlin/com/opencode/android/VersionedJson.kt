package com.opencode.android

import org.json.JSONArray
import org.json.JSONObject

/**
 * Versioned envelope for the JSON values of [OpenCodeSettings] that hold more than one entry
 * (the repository map, the recent editor files, the per-file language overrides).
 *
 * [AppPreferences] already versions the store as a whole, but a single preference value must be
 * able to change shape on its own: the settings screen may add a field to the repository map long
 * before the store schema changes. Wrapping the value keeps a future migration local to the key
 * and, more importantly, lets a downgraded build recognise data written by a newer one instead of
 * misreading it as a plain object.
 *
 * The wrapper is `{"schemaVersion":1,"data":<value>}`. A value written before the wrapper existed
 * is still a bare object/array; [decodeObject] and [decodeArray] accept it and the next write
 * upgrades it in place, so no eager migration pass is needed.
 */
internal object VersionedJson {

    /** Current shape of the wrapped preference values. */
    const val SCHEMA_VERSION = 1

    private const val FIELD_SCHEMA = "schemaVersion"
    private const val FIELD_DATA = "data"

    /** Wrap [value] in the versioned envelope. */
    fun encodeObject(value: JSONObject): String = wrap(value)

    /** Wrap [value] in the versioned envelope. */
    fun encodeArray(value: JSONArray): String = wrap(value)

    /**
     * Read an object written by [encodeObject], or a legacy bare object.
     *
     * A payload from a newer schema is ignored: the caller sees an empty object instead of
     * guessing at fields it does not understand and writing them back in the old shape.
     */
    fun decodeObject(raw: String?): JSONObject {
        val value = raw?.trim()
        if (value.isNullOrEmpty()) return JSONObject()
        return try {
            val wrapper = JSONObject(value)
            if (!wrapper.has(FIELD_SCHEMA)) return wrapper
            if (wrapper.optInt(FIELD_SCHEMA, 0) > SCHEMA_VERSION) return JSONObject()
            wrapper.optJSONObject(FIELD_DATA) ?: JSONObject()
        } catch (e: Exception) {
            JSONObject()
        }
    }

    /** Read an array written by [encodeArray], or a legacy bare array. */
    fun decodeArray(raw: String?): JSONArray {
        val value = raw?.trim()
        if (value.isNullOrEmpty()) return JSONArray()
        return try {
            if (value.startsWith("[")) return JSONArray(value)
            val wrapper = JSONObject(value)
            if (wrapper.optInt(FIELD_SCHEMA, 0) > SCHEMA_VERSION) return JSONArray()
            wrapper.optJSONArray(FIELD_DATA) ?: JSONArray()
        } catch (e: Exception) {
            JSONArray()
        }
    }

    private fun wrap(value: Any): String =
        JSONObject()
            .put(FIELD_SCHEMA, SCHEMA_VERSION)
            .put(FIELD_DATA, value)
            .toString()
}
