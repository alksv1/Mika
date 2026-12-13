package com.wangzan101.mika.files

import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.settings.AuthorizedDeviceDirectory
import com.wangzan101.mika.settings.DeviceDirectory
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest
import org.junit.Assert.*
import org.junit.Test

class DeviceDirectoriesTest {
    private val canonical = DeviceDirectoryStore(FeatureFlagsCapsuleTest.MemoryPrefs())::canonical

    private fun saf(
        uri: String,
        name: String,
        location: String?,
        available: Boolean = true,
        writable: Boolean = true,
        canCreate: Boolean = available && writable,
        authority: String? = "com.android.externalstorage.documents",
    ) = SafGrantSnapshot(uri, FolderFiles.safRootPath(uri), name, location, available, writable, canCreate, authority)

    private fun saved(
        path: String,
        name: String,
        description: String = "",
        source: String = "user",
        allowed: Boolean = true,
        recursive: Boolean = true,
    ) = DeviceDirectory(path, name, description, source, allowed, recursive)

    @Test fun discoversSafSdCloudAndShellDirectoriesUnderUnifiedFolderIds() {
        val internalSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADocuments", "Documents", "/storage/emulated/0/Documents")
        val sdSaf = saf("content://com.android.externalstorage.documents/tree/ABCD-1234%3APhotos", "Photos", "/storage/ABCD-1234/Photos", writable = false)
        val cloudSaf = saf("content://com.google.android.apps.docs.storage/tree/drive-1", "Drive", null, authority = "com.google.android.apps.docs.storage")
        val shellDownload = saved("/sdcard/Download", "Download", description = "Browser downloads")
        val oldUnauthorized = saved("/sdcard/Legacy", "Legacy", description = "Old notes", allowed = false, recursive = false)

        val discovered = discoverDeviceDirectories(
            grants = listOf(internalSaf, sdSaf, cloudSaf),
            saved = listOf(shellDownload, oldUnauthorized),
            canonical = canonical,
            shellStatus = { "ok" },
        )

        assertEquals(listOf("Download", "Legacy", "Documents", "Photos", "Drive"), discovered.map { it.name })
        assertTrue(discovered.all { FolderFiles.owns(it.id) })
        assertEquals(5, discovered.map { it.id }.toSet().size)

        val dl = discovered.single { it.name == "Download" }
        assertEquals(FolderFiles.shellRootPath("/storage/emulated/0/Download"), dl.id)
        assertEquals(DeviceDirectoryChannel.Shell, dl.channel)
        assertEquals("Browser downloads", dl.description)
        assertTrue(dl.readable && !dl.writable && dl.recursive)

        val legacy = discovered.single { it.name == "Legacy" }
        assertEquals(DeviceDirectoryChannel.None, legacy.channel)
        assertEquals("Old notes", legacy.description)
        assertFalse(legacy.readable || legacy.writable || legacy.recursive)
        assertEquals("denied", legacy.status)

        val docs = discovered.single { it.name == "Documents" }
        assertEquals(internalSaf.path, docs.id)
        assertEquals("/storage/emulated/0/Documents", docs.displayLocation)
        assertTrue(docs.savedPaths.isEmpty())
        assertTrue(docs.readable && docs.writable && docs.recursive)

        val sd = discovered.single { it.name == "Photos" }
        assertEquals(sdSaf.path, sd.id)
        assertEquals("/storage/ABCD-1234/Photos", sd.displayLocation)
        assertTrue(sd.readable && !sd.writable && sd.recursive)

        val drive = discovered.single { it.name == "Drive" }
        assertEquals(cloudSaf.path, drive.id)
        assertNull(drive.displayLocation)
        assertEquals("com.google.android.apps.docs.storage", drive.providerAuthority)
        assertTrue(drive.readable && drive.writable && drive.recursive)
    }

    @Test fun deduplicatesSamePhysicalDirectoryPreferringSafAndSurvivingHelperDisconnect() {
        val qqSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FQQ", "QQ", "/storage/emulated/0/Download/QQ")
        val qqSaved = saved("/sdcard/Download/QQ", "QQ", description = "Chat attachments", source = "mika")
        val dlSaved = saved("/sdcard/Download", "Download")
        val probedShell = mutableListOf<String>()

        val discovered = discoverDeviceDirectories(
            grants = listOf(qqSaf),
            saved = listOf(qqSaved, dlSaved),
            canonical = canonical,
            shellStatus = {
                probedShell += it.path
                "helper_unavailable"
            },
        )

        assertEquals(2, discovered.size)
        assertEquals(listOf("/sdcard/Download"), probedShell)

        val qq = discovered.single { it.name == "QQ" }
        assertEquals(qqSaf.path, qq.id)
        assertEquals(DeviceDirectoryChannel.Saf, qq.channel)
        assertEquals("Chat attachments", qq.description)
        assertEquals("mika", qq.descriptionSource)
        assertTrue(qq.readable && qq.writable && qq.recursive)
        assertEquals("ok", qq.status)

        val dl = discovered.single { it.name == "Download" }
        assertEquals(DeviceDirectoryChannel.Shell, dl.channel)
        assertFalse(dl.readable)
        assertEquals("helper_unavailable", dl.status)
    }

    @Test fun duplicateSavedAliasesFoldIntoOneDirectoryWithoutDuplicateKeysOrFalseDeny() {
        val presetUnauthorized = saved("/sdcard/Documents", "Documents", description = "Preset docs", source = "preset", allowed = false, recursive = false)
        val userAuthorized = saved("/storage/emulated/0/Documents", "Documents", description = "", source = "user", allowed = true, recursive = true)
        val authorizedShell = listOf(AuthorizedDeviceDirectory("/storage/emulated/0/Documents", true))
        val docsShellId = FolderFiles.shellRootPath("/storage/emulated/0/Documents")

        for (savedOrder in listOf(listOf(presetUnauthorized, userAuthorized), listOf(userAuthorized, presetUnauthorized))) {
            val discovered = discoverDeviceDirectories(emptyList(), savedOrder, canonical) { "ok" }
            assertEquals(1, discovered.size)
            val entry = discovered.single()
            assertEquals(docsShellId, entry.id)
            assertEquals(DeviceDirectoryChannel.Shell, entry.channel)
            assertTrue(entry.readable && entry.recursive)
            assertEquals("Preset docs", entry.description)
            assertEquals(setOf("/sdcard/Documents", "/storage/emulated/0/Documents"), entry.savedPaths.toSet())

            val resolved = resolveDevicePath("$docsShellId/sub/a.pdf", DevicePathOperation.Import, emptyList(), authorizedShell, savedOrder, canonical)
            assertEquals(ResolvedDevicePath.Shell("/storage/emulated/0/Documents/sub/a.pdf", "/storage/emulated/0/Documents"), resolved)
        }

        val bothAllowed = listOf(
            saved("/sdcard/Documents", "Documents", description = "First", allowed = true, recursive = false),
            saved("/storage/emulated/0/Documents", "Documents", description = "", allowed = true, recursive = true),
        )
        val merged = discoverDeviceDirectories(emptyList(), bothAllowed, canonical) { "ok" }
        assertEquals(1, merged.size)
        assertTrue(merged.single().readable && merged.single().recursive)
        assertEquals(setOf("/sdcard/Documents", "/storage/emulated/0/Documents"), merged.single().savedPaths.toSet())

        val bothDenied = listOf(
            saved("/sdcard/Documents", "Documents", allowed = false, recursive = false),
            saved("/storage/emulated/0/Documents", "Documents", allowed = false, recursive = false),
        )
        assertFalse(discoverDeviceDirectories(emptyList(), bothDenied, canonical) { "ok" }.single().readable)
        assertEquals(
            "denied",
            (resolveDevicePath("$docsShellId/a.pdf", DevicePathOperation.Import, emptyList(), emptyList(), bothDenied, canonical) as ResolvedDevicePath.Denied).code,
        )

        val docsSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADocuments", "Documents", "/storage/emulated/0/Documents")
        val withSaf = discoverDeviceDirectories(listOf(docsSaf), listOf(presetUnauthorized, userAuthorized), canonical) { "ok" }
        assertEquals(1, withSaf.size)
        assertEquals(docsSaf.path, withSaf.single().id)
        assertEquals(setOf("/sdcard/Documents", "/storage/emulated/0/Documents"), withSaf.single().savedPaths.toSet())
    }

    @Test fun nestedSafUnderRecursiveShellParentPrefersSafAndFailsClosedWhenUnavailable() {
        val dlShellId = FolderFiles.shellRootPath("/storage/emulated/0/Download")
        val qqSafAvailable = saf("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FQQ", "QQ", "/storage/emulated/0/Download/QQ", available = true)
        val qqSafUnavailable = qqSafAvailable.copy(available = false)
        val dlSaved = saved("/sdcard/Download", "Download", allowed = true, recursive = true)
        val secretSaved = saved("/sdcard/Download/Secret", "Secret", allowed = false, recursive = false)
        val dlAuth = listOf(AuthorizedDeviceDirectory("/sdcard/Download", true))
        val savedAll = listOf(dlSaved, secretSaved)

        assertEquals(
            ResolvedDevicePath.Saf(qqSafAvailable.path),
            resolveDevicePath("$dlShellId/QQ", DevicePathOperation.List, listOf(qqSafAvailable), dlAuth, savedAll, canonical),
        )
        assertEquals(
            ResolvedDevicePath.Saf("${qqSafAvailable.path}/sub/a.pdf"),
            resolveDevicePath("$dlShellId/QQ/sub/a.pdf", DevicePathOperation.Import, listOf(qqSafAvailable), dlAuth, savedAll, canonical),
        )

        for (path in listOf("$dlShellId/QQ", "$dlShellId/QQ/sub/a.pdf")) {
            val resolved = resolveDevicePath(path, DevicePathOperation.Import, listOf(qqSafUnavailable), dlAuth, savedAll, canonical)
            assertEquals(path, "folder_access_denied", (resolved as ResolvedDevicePath.Denied).code)
        }

        assertEquals(
            "denied",
            (resolveDevicePath("$dlShellId/Secret/a.pdf", DevicePathOperation.Import, emptyList(), dlAuth, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )

        val flatAuth = listOf(AuthorizedDeviceDirectory("/sdcard/Download", false))
        assertEquals(
            "denied",
            (resolveDevicePath("$dlShellId/QQ/a.pdf", DevicePathOperation.Import, listOf(qqSafAvailable), flatAuth, listOf(dlSaved), canonical) as ResolvedDevicePath.Denied).code,
        )

        assertEquals(
            qqSafAvailable.path,
            resolveShellChildPath("/storage/emulated/0/Download/QQ", "/storage/emulated/0/Download", dlShellId, "/storage/emulated/0/Download", listOf(qqSafAvailable), savedAll, canonical, omitDenied = false),
        )
        assertNull(
            resolveShellChildPath("/storage/emulated/0/Download/QQ/a.pdf", "/storage/emulated/0/Download", dlShellId, "/storage/emulated/0/Download", listOf(qqSafUnavailable), savedAll, canonical, omitDenied = true),
        )
        assertNull(
            resolveShellChildPath("/storage/emulated/0/Download/Secret/a.pdf", "/storage/emulated/0/Download", dlShellId, "/storage/emulated/0/Download", emptyList(), savedAll, canonical, omitDenied = true),
        )
        assertEquals(
            "$dlShellId/other.pdf",
            resolveShellChildPath("/storage/emulated/0/Download/other.pdf", "/storage/emulated/0/Download", dlShellId, "/storage/emulated/0/Download", listOf(qqSafAvailable), savedAll, canonical, omitDenied = true),
        )
    }

    @Test fun sameNameDirectoriesAreDistinguishedByLocationAndProviderNeverMergedByName() {
        val grants = listOf(
            saf("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FMika", "Mika", "/storage/emulated/0/Download/Mika"),
            saf("content://com.android.externalstorage.documents/tree/primary%3ADocuments%2FMika", "Mika", "/storage/emulated/0/Documents/Mika"),
            saf("content://com.android.externalstorage.documents/tree/ABCD-1234%3ADownload%2FMika", "Mika", "/storage/ABCD-1234/Download/Mika"),
            saf("content://com.google.android.apps.docs.storage/tree/acc1-mika", "Mika", null, authority = "com.google.android.apps.docs.storage"),
            saf("content://com.google.android.apps.docs.storage/tree/acc2-mika", "Mika", null, authority = "com.google.android.apps.docs.storage"),
            saf("content://com.microsoft.skydrive.content.StorageAccessProvider/tree/mika", "Mika", null, authority = "com.microsoft.skydrive.content.StorageAccessProvider"),
        )
        val savedShell = listOf(saved("/sdcard/Music/Mika", "Mika"))

        val discovered = discoverDeviceDirectories(grants, savedShell, canonical) { "ok" }

        assertEquals(7, discovered.size)
        assertEquals(7, discovered.map { it.id }.toSet().size)
        assertTrue(discovered.all { it.name == "Mika" })
        assertEquals(
            setOf("/sdcard/Music/Mika", "/storage/emulated/0/Download/Mika", "/storage/emulated/0/Documents/Mika", "/storage/ABCD-1234/Download/Mika"),
            discovered.mapNotNull { it.displayLocation }.toSet(),
        )
        assertEquals(
            listOf("com.google.android.apps.docs.storage", "com.google.android.apps.docs.storage", "com.microsoft.skydrive.content.StorageAccessProvider"),
            discovered.filter { it.displayLocation == null }.map { it.providerAuthority },
        )
    }

    @Test fun repickingADifferentDirectoryDoesNotInheritOldIdentityOrDescription() {
        val oldDir = saved("/sdcard/OldDir", "OldDir", description = "Tax 2025", allowed = false, recursive = false)
        val pickedOther = saf("content://com.android.externalstorage.documents/tree/primary%3ANewDir", "NewDir", "/storage/emulated/0/NewDir")

        val discovered = discoverDeviceDirectories(listOf(pickedOther), listOf(oldDir), canonical) { "ok" }

        assertEquals(2, discovered.size)
        val oldEntry = discovered.single { it.name == "OldDir" }
        val newEntry = discovered.single { it.name == "NewDir" }
        assertNotEquals(oldEntry.id, newEntry.id)
        assertEquals("Tax 2025", oldEntry.description)
        assertFalse(oldEntry.readable)
        assertEquals("", newEntry.description)
        assertTrue(newEntry.readable)
    }

    @Test fun rejectsNonFolderPathsAndEnforcesFailClosedRevocationAndShellBoundaries() {
        val parentSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADownload", "Download", "/storage/emulated/0/Download")
        val unavailableChildSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FQQ", "QQ", "/storage/emulated/0/Download/QQ", available = false)
        val qqSaved = saved("/sdcard/Download/QQ", "QQ", description = "Has description", allowed = true, recursive = true)
        val flatSaved = saved("/sdcard/Flat", "Flat", allowed = true, recursive = false)
        val revokedShell = saved("/sdcard/Private", "Private", description = "Private clues", allowed = false, recursive = false)
        val authorizedShell = listOf(
            AuthorizedDeviceDirectory("/sdcard/Download", true),
            AuthorizedDeviceDirectory("/sdcard/Download/QQ", true),
            AuthorizedDeviceDirectory("/sdcard/Flat", false),
        )
        val savedAll = listOf(saved("/sdcard/Download", "Download"), qqSaved, flatSaved, revokedShell)

        // Raw physical paths are rejected outright (only /folders/... identifiers are accepted).
        for (raw in listOf("/sdcard/Download", "/sdcard/Download/a.pdf", "/storage/emulated/0/Download/QQ/a.pdf", "/folders")) {
            val resolved = resolveDevicePath(raw, DevicePathOperation.List, listOf(parentSaf), authorizedShell, savedAll, canonical)
            assertEquals(raw, "invalid_folder_path", (resolved as ResolvedDevicePath.Denied).code)
        }

        // Unavailable SAF grant stays unreadable even when Shell is authorized and helper reports ok.
        val discovered = discoverDeviceDirectories(listOf(parentSaf, unavailableChildSaf), savedAll, canonical) { "ok" }
        val qqRow = discovered.single { it.name == "QQ" }
        assertFalse(qqRow.readable || qqRow.writable)
        assertEquals("folder_access_denied", qqRow.status)

        // Revoked / unavailable SAF IDs fail closed without downgrading to parent SAF or Shell.
        val revokedSafId = FolderFiles.safRootPath("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FRemoved")
        assertEquals(
            "folder_access_denied",
            (resolveDevicePath("$revokedSafId/a.pdf", DevicePathOperation.Import, listOf(parentSaf), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )
        assertEquals(
            "folder_access_denied",
            (resolveDevicePath("${unavailableChildSaf.path}/a.pdf", DevicePathOperation.Import, listOf(parentSaf, unavailableChildSaf), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )

        // Unauthorized saved Shell directory with description is denied.
        val privateShellId = FolderFiles.shellRootPath("/storage/emulated/0/Private")
        assertEquals(
            "denied",
            (resolveDevicePath("$privateShellId/a.pdf", DevicePathOperation.Import, emptyList(), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )

        // Non-recursive Shell directory allows root listing and direct child import, rejects subdirs and root import.
        val flatShellId = FolderFiles.shellRootPath("/storage/emulated/0/Flat")
        assertEquals(
            ResolvedDevicePath.Shell("/sdcard/Flat", "/storage/emulated/0/Flat"),
            resolveDevicePath(flatShellId, DevicePathOperation.List, emptyList(), authorizedShell, savedAll, canonical),
        )
        assertEquals(
            ResolvedDevicePath.Shell("/sdcard/Flat/a.txt", "/storage/emulated/0/Flat"),
            resolveDevicePath("$flatShellId/a.txt", DevicePathOperation.Import, emptyList(), authorizedShell, savedAll, canonical),
        )
        assertEquals(
            "not_file",
            (resolveDevicePath(flatShellId, DevicePathOperation.Import, emptyList(), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )
        assertEquals(
            "denied",
            (resolveDevicePath("$flatShellId/sub", DevicePathOperation.List, emptyList(), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )
        assertEquals(
            "denied",
            (resolveDevicePath("$flatShellId/sub/a.txt", DevicePathOperation.Import, emptyList(), authorizedShell, savedAll, canonical) as ResolvedDevicePath.Denied).code,
        )
    }

    @Test fun findDeviceDirectoryMatchesOnlyExactFolderIdAndGatesTaskSafAndRoots() {
        val qqSaf = saf("content://com.android.externalstorage.documents/tree/primary%3ADownload%2FQQ", "QQ", "/storage/emulated/0/Download/QQ")
        val dlSaved = saved("/sdcard/Download", "Download")
        val discovered = discoverDeviceDirectories(listOf(qqSaf), listOf(saved("/sdcard/Download/QQ", "QQ"), dlSaved), canonical) { "ok" }
        val qq = discovered.single { it.name == "QQ" }
        val dl = discovered.single { it.name == "Download" }

        assertEquals(qq, findDeviceDirectory(qq.id, discovered))
        assertEquals(dl, findDeviceDirectory(dl.id, discovered))
        assertNull(findDeviceDirectory("/sdcard/Download", discovered))
        assertNull(findDeviceDirectory("/storage/emulated/0/Download/QQ", discovered))
        assertNull(findDeviceDirectory("QQ", discovered))
        assertNull(findDeviceDirectory("${qq.id}/sub", discovered))

        assertFalse(safAvailableForTask(SandboxStatus.Unsupported("no arm64"), null, readOnly = false))
        assertFalse(safAvailableForTask(SandboxStatus.Ready(false), setOf("web", "device_files"), readOnly = false))
        assertFalse(safAvailableForTask(SandboxStatus.Ready(false), null, readOnly = true))
        assertTrue(safAvailableForTask(SandboxStatus.Ready(false), null, readOnly = false))
        assertTrue(safAvailableForTask(SandboxStatus.NotInstalled, setOf("web", "sandbox"), readOnly = false))

        assertTrue(isDeviceRootListPath(null))
        assertTrue(isDeviceRootListPath("/folders"))
        assertTrue(isDeviceRootListPath("/folders/"))
        assertFalse(isDeviceRootListPath("/folders/a1b2"))
        assertFalse(isDeviceRootListPath("/sdcard/Download"))
    }
}
