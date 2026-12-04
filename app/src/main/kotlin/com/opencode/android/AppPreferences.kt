package com.opencode.android

import android.content.Context
import android.content.SharedPreferences

/**
 * The one versioned preference store of the app.
 *
 * Before the rewrite the app had two independent files: `opencode` held the server password and
 * `opencode_cfg` held every UI/runtime choice. A key could exist in one file without the other
 * knowing, and no file recorded a schema version, so a changed meaning of a key (for example the
 * workspace directory) was indistinguishable from an old value.
 *
 * [OpenCodeSettings] is the typed facade; nothing else calls [SharedPreferences] directly. The
 * legacy files are copied once, synchronously, into [STORE] and are never read again. Keeping them
 * on disk is deliberate: they are a rollback copy for a downgrade, not a second source of truth.
 */
internal object AppPreferences {

    /** Bumped when a stored value changes meaning or moves to a new key. */
    const val SCHEMA_VERSION = 1

    private const val STORE = "opencode_store"
    private const val KEY_SCHEMA = "schema_version"

    /** Password file of the pre-rewrite app. */
    private const val LEGACY_RUNTIME = "opencode"

    /** Settings file of the pre-rewrite settings screen. */
    private const val LEGACY_SETTINGS = "opencode_cfg"

    private val migrationLock = Any()

    /**
     * The current store, migrated on first access.
     *
     * The migration commits before returning, so a service that starts in another thread can
     * never observe a half-migrated schema. Every later access is a plain preference read.
     */
    fun store(context: Context): SharedPreferences {
        val application = context.applicationContext
        val store = application.getSharedPreferences(STORE, Context.MODE_PRIVATE)
        if (store.getInt(KEY_SCHEMA, 0) >= SCHEMA_VERSION) return store
        synchronized(migrationLock) {
            if (store.getInt(KEY_SCHEMA, 0) >= SCHEMA_VERSION) return store
            migrate(application, store)
        }
        return store
    }

    private fun migrate(context: Context, store: SharedPreferences) {
        val editor = store.edit()
        copyAll(context.getSharedPreferences(LEGACY_SETTINGS, Context.MODE_PRIVATE), editor)
        copyAll(context.getSharedPreferences(LEGACY_RUNTIME, Context.MODE_PRIVATE), editor)
        editor.putInt(KEY_SCHEMA, SCHEMA_VERSION)
        // commit(): the caller may spawn a server immediately after reading a setting.
        editor.commit()
    }

    /**
     * Copy every primitive the old files could contain. Unknown types are skipped instead of
     * aborting the migration, so one corrupt entry cannot lock the app out of its settings.
     */
    private fun copyAll(source: SharedPreferences, editor: SharedPreferences.Editor) {
        for ((key, value) in source.all) {
            when (value) {
                is Boolean -> editor.putBoolean(key, value)
                is Float -> editor.putFloat(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is String -> editor.putString(key, value)
                is Set<*> -> {
                    val strings = value.filterIsInstance<String>()
                    if (strings.isNotEmpty()) editor.putStringSet(key, strings.toSet())
                }
            }
        }
    }
}
