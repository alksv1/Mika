package com.wangzan101.mika.settings

import org.junit.Assert.*
import org.junit.Test

class DeviceDirectoryStoreTest {
    @Test fun descriptionsAreSharedByStableIdentifierAndSurviveDownloadToggle() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val task = DeviceDirectoryStore(prefs)
        val settings = DeviceDirectoryStore(prefs)
        val paths = listOf("/folders/internal", "/folders/sd", "/folders/cloud", "/folders/download")
        paths.forEach { settings.updateDescription(it, "Notes in $it") }
        assertFalse(task.download().enabled)
        settings.setDownload(true)
        assertTrue(task.download().enabled)
        task.setDownload(false)
        paths.forEach {
            assertEquals("Notes in $it", task.description(it))
            task.updateDescription(it, "")
            assertEquals("", settings.description(it))
        }
        assertEquals(2L, settings.download().revision)
    }

    @Test fun oldShellGrantsAndCorruptLegacyJsonNeverEnableDownload() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        for (old in listOf("{", """[{"path":"/sdcard/Download","allowed":true}]""")) {
            prefs.edit().putString("directories", old).apply()
            assertFalse(DeviceDirectoryStore(prefs).download().enabled)
        }
    }

    @Test fun failedCommitFailsClosedEvenIfPreferencesWereMutated() {
        val base = FeatureFlagsCapsuleTest.MemoryPrefs()
        val prefs = object : android.content.SharedPreferences by base {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = base.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putBoolean(key: String, value: Boolean) = apply { editor.putBoolean(key, value) }
                    override fun putLong(key: String, value: Long) = apply { editor.putLong(key, value) }
                    override fun commit(): Boolean { editor.commit(); return false }
                }
            }
        }
        val store = DeviceDirectoryStore(prefs)
        assertThrows(IllegalStateException::class.java) { store.setDownload(true) }
        assertFalse(DeviceDirectoryStore(prefs).download().enabled)
    }
}
