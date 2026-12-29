package com.safetylog.app.data.sync

import android.content.SharedPreferences
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SyncAccountStateTest {

    private class FakePrefs : SharedPreferences {
        val data = mutableMapOf<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = (data[key] as? String) ?: defValue
        override fun getStringSet(key: String?, defValues: Set<String>?) = defValues
        override fun getInt(key: String?, defValue: Int): Int = (data[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (data[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (data[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (data[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = Editor(data)
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}

        class Editor(private val data: MutableMap<String, Any?>) : SharedPreferences.Editor {
            override fun putString(key: String?, value: String?): SharedPreferences.Editor { if (key != null) data[key] = value; return this }
            override fun putStringSet(key: String?, values: Set<String>?): SharedPreferences.Editor { if (key != null) data[key] = values; return this }
            override fun putInt(key: String?, value: Int): SharedPreferences.Editor { if (key != null) data[key] = value; return this }
            override fun putLong(key: String?, value: Long): SharedPreferences.Editor { if (key != null) data[key] = value; return this }
            override fun putFloat(key: String?, value: Float): SharedPreferences.Editor { if (key != null) data[key] = value; return this }
            override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor { if (key != null) data[key] = value; return this }
            override fun remove(key: String?): SharedPreferences.Editor { if (key != null) data.remove(key); return this }
            override fun clear(): SharedPreferences.Editor { data.clear(); return this }
            override fun commit(): Boolean = true
            override fun apply() = Unit
        }
    }

    @Test
    fun clearPrefsWipesSyncConfigAndOutboxButNotOtherPrefs() {
        val syncPrefs = FakePrefs()
        val outboxPrefs = FakePrefs()
        val themePrefs = FakePrefs()
        syncPrefs.edit()
            .putString("sync_rest_endpoint", "https://sync.acme.example/v1/sync")
            .putString("pending_backup_uri", "content://tree/old")
            .apply()
        outboxPrefs.edit()
            .putString("dispatch_outbox", "[{\"id\":\"sync-1\",\"payload\":\"{}\",\"queuedAt\":1,\"owner\":\"old@example.com\"}]")
            .apply()
        themePrefs.edit().putString("theme_mode", "dark").apply()

        val cleared = SyncAccountState.clearPrefs(
            mapOf(
                SyncAccountState.SYNC_PREFS to syncPrefs,
                SyncAccountState.OUTBOX_PREFS to outboxPrefs
            )
        )
        assertEquals(2, cleared)
        assertTrue(syncPrefs.data.isEmpty())
        assertTrue(outboxPrefs.data.isEmpty())
        assertNull(syncPrefs.getString("sync_rest_endpoint", null))
        assertNull(outboxPrefs.getString("dispatch_outbox", null))
        assertEquals("dark", themePrefs.getString("theme_mode", null))
    }
}
