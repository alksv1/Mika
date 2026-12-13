package com.wangzan101.mika.settings

import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import org.junit.Assert.*
import org.junit.Test

class DeviceDirectoryStoreTest {
    @Test fun defaultsAreSafeAndDownloadToggleSyncsTopLevelOnlyPolicy() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val store = DeviceDirectoryStore(prefs, userId = 10)
        assertFalse(store.downloadTopLevelEnabled())
        assertTrue(store.descriptions().isEmpty())
        assertTrue(store.authorizationSnapshot().directories.isEmpty())

        store.setDownloadTopLevelEnabled(true)
        val reloaded = DeviceDirectoryStore(prefs, userId = 10)
        assertTrue(reloaded.downloadTopLevelEnabled())
        assertEquals(
            listOf(AuthorizedDeviceDirectory("/storage/emulated/10/Download", includeSubdirectories = false)),
            reloaded.authorizationSnapshot().directories,
        )
        assertEquals(1L, reloaded.authorizationSnapshot().revision)

        reloaded.setDownloadTopLevelEnabled(false)
        assertFalse(store.downloadTopLevelEnabled())
        assertTrue(store.authorizationSnapshot().directories.isEmpty())
        assertEquals(2L, store.authorizationSnapshot().revision)
    }

    @Test fun singleFieldDescriptionCoversAllFolderRootsAndCanBeCleared() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val store = DeviceDirectoryStore(prefs)
        val safRoot = "/folders/a1b2c3d4e5f6a1b2c3d4e5f6"
        val cloudRoot = "/folders/00112233445566778899aabb"

        assertEquals("Work invoices", store.setDescription(safRoot, "  Work invoices  "))
        assertEquals("Cloud archive", store.setDescription(cloudRoot, "Cloud archive"))
        assertEquals("Recent downloads", store.setDescription(FolderFiles.DOWNLOAD_PATH, "Recent downloads"))
        assertEquals("Work invoices", DeviceDirectoryStore(prefs).description(safRoot))
        assertEquals("Cloud archive", DeviceDirectoryStore(prefs).description(cloudRoot))
        assertEquals("Recent downloads", DeviceDirectoryStore(prefs).description(FolderFiles.DOWNLOAD_PATH))

        // Clearing with blank removes the entry; toggling Download preserves its description.
        assertEquals("", store.setDescription(safRoot, "   "))
        assertEquals("", store.description(safRoot))
        store.setDownloadTopLevelEnabled(true)
        store.setDownloadTopLevelEnabled(false)
        assertEquals("Recent downloads", store.description(FolderFiles.DOWNLOAD_PATH))

        // Removing a SAF folder explicitly clears its saved description.
        store.removeDescription(cloudRoot)
        assertEquals("", store.description(cloudRoot))

        // Rejects non-root identifiers, physical paths, and oversized descriptions.
        for (bad in listOf("/sdcard/Download", "/storage/emulated/0/Docs", "/folders", "/folders/a/sub", "/folders/a/../b")) {
            assertThrows(IllegalArgumentException::class.java) { store.setDescription(bad, "x") }
        }
        assertThrows(IllegalArgumentException::class.java) {
            store.setDescription(safRoot, "a".repeat(DeviceDirectoryStore.MAX_DESCRIPTION_LENGTH + 1))
        }
    }

    @Test fun legacyV1AndCorruptDataUpgradeSafelyWithoutCrashing() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        // Phase 1 bare array of physical paths
        prefs.edit().putString("directories", """[{"path":"/sdcard/Old","name":"Old","description":"hint","source":"user","allowed":true}]""").commit()
        val fromPhase1 = DeviceDirectoryStore(prefs)
        assertFalse(fromPhase1.downloadTopLevelEnabled())
        assertTrue(fromPhase1.authorizationSnapshot().directories.isEmpty())
        assertTrue(fromPhase1.descriptions().isEmpty())

        // Schema v1 with custom Shell paths: ignored safely, revision advances so live helper clears stale roots
        prefs.edit().putString(
            "directories",
            """{"schemaVersion":1,"revision":7,"directories":[{"path":"/sdcard/Documents","name":"Documents","description":"docs","source":"user","allowed":true,"includeSubdirectories":true}]}""",
        ).commit()
        val fromV1 = DeviceDirectoryStore(prefs)
        assertFalse(fromV1.downloadTopLevelEnabled())
        assertTrue(fromV1.authorizationSnapshot().directories.isEmpty())
        assertEquals(8L, fromV1.authorizationSnapshot().revision)
        fromV1.setDownloadTopLevelEnabled(true)
        assertTrue(prefs.getString("directories", null)!!.contains("\"schemaVersion\":2"))

        // Corrupt JSON recovers cleanly instead of crashing
        prefs.edit().putString("directories", "{broken json").commit()
        val fromCorrupt = DeviceDirectoryStore(prefs)
        assertFalse(fromCorrupt.downloadTopLevelEnabled())
        assertTrue(fromCorrupt.descriptions().isEmpty())

        // Unknown future schema still fails closed
        prefs.edit().putString("directories", """{"schemaVersion":99,"revision":9}""").commit()
        assertThrows(IllegalStateException::class.java) { fromCorrupt.authorizationSnapshot() }
    }

    @Test fun syncAcknowledgementRequiresCurrentRevision() {
        val store = DeviceDirectoryStore(FeatureFlagsCapsuleTest.MemoryPrefs())
        store.setDownloadTopLevelEnabled(true)
        assertNull(store.syncedRevision().value)
        val first = store.authorizationSnapshot().revision
        assertTrue(store.acknowledgeSynced(first))
        // Editing descriptions does not invalidate helper policy sync.
        store.setDescription(FolderFiles.DOWNLOAD_PATH, "Downloads")
        assertEquals(first, store.syncedRevision().value)

        store.setDownloadTopLevelEnabled(false)
        assertNull(store.syncedRevision().value)
        assertFalse(store.acknowledgeSynced(first))
        val second = store.authorizationSnapshot().revision
        assertTrue(store.acknowledgeSynced(second))
        store.clearSync()
        assertNull(store.syncedRevision().value)
    }

    @Test fun concurrentStoresDoNotLoseDescriptionUpdates() {
        val prefs = FeatureFlagsCapsuleTest.MemoryPrefs()
        val first = DeviceDirectoryStore(prefs)
        val second = DeviceDirectoryStore(prefs)
        val a = "/folders/aaaaaaaaaaaaaaaaaaaaaaaa"
        val b = "/folders/bbbbbbbbbbbbbbbbbbbbbbbb"
        val threads = listOf(
            Thread { repeat(100) { first.setDescription(a, "alpha $it") } },
            Thread { repeat(100) { second.setDescription(b, "beta $it") } },
        )
        threads.forEach { it.start() }
        threads.forEach { it.join() }
        assertEquals("alpha 99", first.description(a))
        assertEquals("beta 99", first.description(b))
    }

    @Test fun failedCommitFailsClosedEvenIfPreferencesWereMutated() {
        val base = FeatureFlagsCapsuleTest.MemoryPrefs()
        val prefs = object : android.content.SharedPreferences by base {
            override fun edit(): android.content.SharedPreferences.Editor {
                val editor = base.edit()
                return object : android.content.SharedPreferences.Editor by editor {
                    override fun putString(key: String, value: String?): android.content.SharedPreferences.Editor {
                        editor.putString(key, value)
                        return this
                    }
                    override fun commit(): Boolean { editor.commit(); return false }
                }
            }
        }
        val store = DeviceDirectoryStore(prefs)
        assertThrows(IllegalStateException::class.java) { store.setDownloadTopLevelEnabled(true) }
        assertThrows(IllegalStateException::class.java) { DeviceDirectoryStore(prefs).authorizationSnapshot() }
        assertNull(store.syncedRevision().value)
    }
}
