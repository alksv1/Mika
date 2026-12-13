package com.wangzan101.mika.task

import com.wangzan101.mika.core.cap.devicefiles.DeviceFilePage
import com.wangzan101.mika.core.cap.sandbox.FolderEntry
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderPage
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.settings.FeatureFlagsCapsuleTest
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AndroidDeviceFilesTest {
    private val safInternal = SafRoot(
        path = "/folders/111111111111111111111111",
        name = "Docs",
        available = true,
        canCreate = true,
        displayLocation = "/storage/emulated/0/Documents/Docs",
        provider = null,
        remote = false,
    )
    private val safSdCard = SafRoot(
        path = "/folders/222222222222222222222222",
        name = "Docs",
        available = true,
        canCreate = false,
        displayLocation = "/storage/ABCD-1234/Docs",
        provider = null,
        remote = false,
    )
    private val safNested = SafRoot(
        path = "/folders/333333333333333333333333",
        name = "Invoices",
        available = true,
        canCreate = true,
        displayLocation = "/storage/emulated/0/Documents/Docs/Invoices",
        provider = null,
        remote = false,
    )
    private val safCloud = SafRoot(
        path = "/folders/444444444444444444444444",
        name = "Docs",
        available = true,
        canCreate = false,
        displayLocation = null,
        provider = "Google Drive",
        remote = true,
    )

    private fun newStore() = DeviceDirectoryStore(FeatureFlagsCapsuleTest.MemoryPrefs(), userId = 0)

    @Test fun rootDiscoveryIncludesMetadataDistinguishesSameNamesAndHandlesHelperDisconnect() = runTest {
        val store = newStore()
        store.setDownloadTopLevelEnabled(true)
        store.setDescription(safInternal.path, "Local work docs")
        store.setDescription(safCloud.path, "Drive backup")
        store.setDescription(FolderFiles.DOWNLOAD_PATH, "Top-level downloads")
        var helperOnline = false
        var safCalls = 0

        val engine = DeviceFilesEngine(
            store = store,
            safRoots = { listOf(safInternal, safSdCard, safCloud) },
            safList = { path, _, _ ->
                safCalls++
                FolderPage(listOf(FolderEntry("$path/a.txt", "a.txt", false, true, size = 10)))
            },
            safSearch = { q -> DeviceFileSearchResult(emptyList(), 0, false, searched = q.paths) },
            safImport = { p, _ -> DeviceFileImport("/workspace/inbox/${p.substringAfterLast('/')}", 10) },
            helperConnected = { helperOnline },
            downloadList = { _, _ -> error("helper should not be called while disconnected") },
            downloadSearch = { error("helper should not be called while disconnected") },
            downloadImport = { _, _ -> error("helper should not be called while disconnected") },
        )

        // Helper disconnected: SAF roots remain fully available and distinguishable; Download is marked unavailable without leaking files.
        val offlineRoots = engine.list(null, null, 100)
        assertEquals(listOf(safInternal.path, safSdCard.path, safCloud.path), offlineRoots.entries.map { it.path })
        assertEquals("Local work docs", offlineRoots.entries[0].description)
        assertEquals("/storage/emulated/0/Documents/Docs", offlineRoots.entries[0].displayLocation)
        assertEquals("/storage/ABCD-1234/Docs", offlineRoots.entries[1].displayLocation)
        assertEquals("Google Drive", offlineRoots.entries[2].provider)
        assertEquals(true, offlineRoots.entries[2].remote)
        assertEquals(listOf(FolderFiles.DOWNLOAD_PATH), offlineRoots.unavailable.map { it.path })
        assertEquals("helper_unavailable", offlineRoots.unavailable.single().reason)

        // SAF listing works unaffected while helper is disconnected.
        assertEquals(listOf("${safInternal.path}/a.txt"), engine.list(safInternal.path, null, 10).entries.map { it.path })
        assertEquals(1, safCalls)

        // Direct Download access fails closed while helper is disconnected.
        val err = runCatching { engine.list(FolderFiles.DOWNLOAD_PATH, null, 10) }.exceptionOrNull() as SandboxError
        assertEquals("helper_unavailable", err.code)

        // Reconnect helper: Download appears as non-recursive, read-only root with its single description.
        helperOnline = true
        val onlineRoots = engine.list("/folders", null, 100)
        val dl = onlineRoots.entries.single { it.path == FolderFiles.DOWNLOAD_PATH }
        assertEquals("Download", dl.name)
        assertEquals("Top-level downloads", dl.description)
        assertEquals(false, dl.writable)
        assertEquals(false, dl.recursive)
        assertTrue(onlineRoots.unavailable.isEmpty())
    }

    @Test fun downloadIsTopLevelOnlyNeverLeaksSubdirsAndRejectsPhysicalPaths() = runTest {
        val store = newStore()
        var helperCalled = false

        val engine = DeviceFilesEngine(
            store = store,
            safRoots = { emptyList() },
            safList = { _, _, _ -> error("no saf") },
            safSearch = { error("no saf") },
            safImport = { _, _ -> error("no saf") },
            helperConnected = { true },
            downloadList = { _, _ ->
                helperCalled = true
                // Even if a buggy helper included a directory entry, engine strips it defensively.
                DeviceFilePage(listOf(
                    DeviceFileEntry("QQ", "${FolderFiles.DOWNLOAD_PATH}/QQ", isDirectory = true),
                    DeviceFileEntry("receipt.pdf", "${FolderFiles.DOWNLOAD_PATH}/receipt.pdf", isDirectory = false, size = 50),
                ))
            },
            downloadSearch = {
                helperCalled = true
                DeviceFileSearchResult(listOf(
                    DeviceFileEntry("QQ", "${FolderFiles.DOWNLOAD_PATH}/QQ", isDirectory = true),
                    DeviceFileEntry("nested.pdf", "${FolderFiles.DOWNLOAD_PATH}/QQ/nested.pdf", isDirectory = false),
                    DeviceFileEntry("receipt.pdf", "${FolderFiles.DOWNLOAD_PATH}/receipt.pdf", isDirectory = false, size = 50),
                ), visited = 2, truncated = false, searched = listOf(FolderFiles.DOWNLOAD_PATH))
            },
            downloadImport = { path, _ ->
                helperCalled = true
                DeviceFileImport("/workspace/inbox/${path.substringAfterLast('/')}", 50)
            },
        )

        // Default OFF: Download is completely hidden and denied without calling helper.
        assertTrue(engine.list(null, null, 100).entries.isEmpty())
        assertEquals("device_access_denied", (runCatching { engine.list(FolderFiles.DOWNLOAD_PATH, null, 10) }.exceptionOrNull() as SandboxError).code)
        assertEquals("device_access_denied", (runCatching { engine.importFile("${FolderFiles.DOWNLOAD_PATH}/receipt.pdf", "ws") }.exceptionOrNull() as SandboxError).code)
        assertFalse(helperCalled)

        // Raw physical paths are always rejected.
        for (raw in listOf("/sdcard/Download", "/storage/emulated/0/Download/receipt.pdf")) {
            assertEquals("invalid_folder_path", (runCatching { engine.list(raw, null, 10) }.exceptionOrNull() as SandboxError).code)
            assertEquals("invalid_folder_path", (runCatching { engine.importFile(raw, "ws") }.exceptionOrNull() as SandboxError).code)
        }

        // Enable Download: top-level files work; subfolders are strictly rejected without touching helper.
        store.setDownloadTopLevelEnabled(true)
        assertEquals("not_a_directory", (runCatching { engine.list("${FolderFiles.DOWNLOAD_PATH}/QQ", null, 10) }.exceptionOrNull() as SandboxError).code)
        assertEquals("not_a_directory", (runCatching { engine.search(DeviceFileSearchQuery(paths = listOf("${FolderFiles.DOWNLOAD_PATH}/QQ"))) }.exceptionOrNull() as SandboxError).code)
        assertEquals("not_a_file", (runCatching { engine.importFile("${FolderFiles.DOWNLOAD_PATH}/QQ/nested.pdf", "ws") }.exceptionOrNull() as SandboxError).code)
        assertFalse(helperCalled)

        assertEquals(listOf("${FolderFiles.DOWNLOAD_PATH}/receipt.pdf"), engine.list(FolderFiles.DOWNLOAD_PATH, null, 10).entries.map { it.path })
        assertEquals(listOf("${FolderFiles.DOWNLOAD_PATH}/receipt.pdf"), engine.search(DeviceFileSearchQuery(paths = listOf(FolderFiles.DOWNLOAD_PATH))).entries.map { it.path })
        assertEquals("/workspace/inbox/receipt.pdf", engine.importFile("${FolderFiles.DOWNLOAD_PATH}/receipt.pdf", "ws").path)
    }

    @Test fun revokedSafFailsClosedImmediatelyAndNeverFallsBackToHelper() = runTest {
        val store = newStore()
        store.setDownloadTopLevelEnabled(true)
        var helperTouched = false
        var safRevoked = true

        val engine = DeviceFilesEngine(
            store = store,
            safRoots = { if (safRevoked) emptyList() else listOf(safInternal) },
            safList = { _, _, _ -> throw SandboxError("folder_access_denied", "Revoked", true) },
            safSearch = { throw SandboxError("folder_access_denied", "Revoked", true) },
            safImport = { _, _ -> throw SandboxError("folder_access_denied", "Revoked", true) },
            helperConnected = { true },
            downloadList = { _, _ -> helperTouched = true; DeviceFilePage(emptyList()) },
            downloadSearch = { helperTouched = true; DeviceFileSearchResult(emptyList(), 0, false) },
            downloadImport = { _, _ -> helperTouched = true; DeviceFileImport("/workspace/inbox/x", 1) },
        )

        assertEquals("folder_access_denied", (runCatching { engine.list(safInternal.path, null, 10) }.exceptionOrNull() as SandboxError).code)
        assertEquals("folder_access_denied", (runCatching { engine.search(DeviceFileSearchQuery(paths = listOf(safInternal.path))) }.exceptionOrNull() as SandboxError).code)
        assertEquals("folder_access_denied", (runCatching { engine.importFile("${safInternal.path}/a.txt", "ws") }.exceptionOrNull() as SandboxError).code)
        assertFalse(helperTouched)
    }

    @Test fun crossDirectorySearchDeduplicatesSkipsRemoteReportsPartialFailuresAndRespectsSharedBudgets() = runTest {
        val store = newStore()
        store.setDownloadTopLevelEnabled(true)
        var cloudSearched = false
        var clock = 1_000L

        val brokenSaf = safSdCard.copy(available = false)
        val engine = DeviceFilesEngine(
            store = store,
            safRoots = { listOf(safInternal, safNested, safCloud, brokenSaf) },
            safList = { _, _, _ -> FolderPage(emptyList()) },
            safSearch = { q ->
                val target = q.paths.single()
                when (target) {
                    safInternal.path -> {
                        clock += 100
                        DeviceFileSearchResult(
                            entries = listOf(
                                DeviceFileEntry("jan.pdf", "${safInternal.path}/Invoices/jan.pdf", false),
                                DeviceFileEntry("readme.md", "${safInternal.path}/readme.md", false),
                            ),
                            visited = 5,
                            truncated = false,
                        )
                    }
                    safNested.path -> {
                        // Same physical file as safInternal/Invoices/jan.pdf -> must be deduplicated!
                        DeviceFileSearchResult(
                            entries = listOf(
                                DeviceFileEntry("jan.pdf", "${safNested.path}/jan.pdf", false),
                                DeviceFileEntry("feb.pdf", "${safNested.path}/feb.pdf", false),
                            ),
                            visited = 4,
                            truncated = false,
                        )
                    }
                    safCloud.path -> {
                        cloudSearched = true
                        DeviceFileSearchResult(
                            entries = listOf(DeviceFileEntry("cloud.pdf", "${safCloud.path}/cloud.pdf", false)),
                            visited = 2,
                            truncated = false,
                        )
                    }
                    else -> throw SandboxError("folder_access_denied", "Unavailable", true)
                }
            },
            safImport = { _, _ -> DeviceFileImport("/workspace/inbox/x", 1) },
            helperConnected = { false }, // Download fails in global search
            downloadList = { _, _ -> DeviceFilePage(emptyList()) },
            downloadSearch = { DeviceFileSearchResult(emptyList(), 0, false) },
            downloadImport = { _, _ -> DeviceFileImport("/workspace/inbox/x", 1) },
            nowMs = { clock },
        )

        // 1. Global search: searches local available SAF roots, deduplicates jan.pdf, skips cloud by default, reports broken SAF & offline Download in failed!
        val global = engine.search(DeviceFileSearchQuery(paths = emptyList(), maxEntries = 100, maxResults = 100, timeoutMs = 2000))
        assertFalse(cloudSearched)
        assertEquals(listOf(safInternal.path, safNested.path), global.searched)
        assertEquals(listOf("jan.pdf", "readme.md", "feb.pdf"), global.entries.map { it.name })
        assertEquals(9, global.visited)
        assertEquals(listOf(safCloud.path), global.skipped.map { it.path })
        assertEquals("remote_provider", global.skipped.single().reason)
        assertEquals(setOf(brokenSaf.path, FolderFiles.DOWNLOAD_PATH), global.failed.map { it.path }.toSet())

        // 2. Explicit remote search works on demand!
        val explicitCloud = engine.search(DeviceFileSearchQuery(paths = listOf(safCloud.path)))
        assertTrue(cloudSearched)
        assertEquals(listOf("${safCloud.path}/cloud.pdf"), explicitCloud.entries.map { it.path })

        // 3. Shared visited budget stops remaining directories cleanly and records them in skipped.
        val entryLimited = engine.search(DeviceFileSearchQuery(paths = listOf(safInternal.path, safNested.path), maxEntries = 5, maxResults = 100, timeoutMs = 2000))
        assertTrue(entryLimited.truncated)
        assertEquals("max_entries", entryLimited.reason)
        assertEquals(listOf(safInternal.path), entryLimited.searched)
        assertEquals(listOf(safNested.path), entryLimited.skipped.map { it.path })

        // 4. Shared timeout budget stops remaining directories cleanly.
        val timeLimited = engine.search(DeviceFileSearchQuery(paths = listOf(safInternal.path, safNested.path), maxEntries = 100, maxResults = 100, timeoutMs = 50))
        assertTrue(timeLimited.truncated)
        assertEquals("timeout", timeLimited.reason)
        assertEquals(listOf(safNested.path), timeLimited.skipped.map { it.path })

        // 5. Shared maxResults budget caps combined results and reports skipped directories.
        val resultLimited = engine.search(DeviceFileSearchQuery(paths = listOf(safInternal.path, safNested.path), maxEntries = 100, maxResults = 2, timeoutMs = 2000))
        assertTrue(resultLimited.truncated)
        assertEquals("max_results", resultLimited.reason)
        assertEquals(2, resultLimited.entries.size)
        assertEquals(listOf(safNested.path), resultLimited.skipped.map { it.path })
    }

    @Test fun updateDescriptionSupportsAllDiscoveredRootsAndClearing() = runTest {
        val store = newStore()
        store.setDownloadTopLevelEnabled(true)
        val engine = DeviceFilesEngine(
            store = store,
            safRoots = { listOf(safInternal, safCloud) },
            safList = { _, _, _ -> FolderPage(emptyList()) },
            safSearch = { DeviceFileSearchResult(emptyList(), 0, false) },
            safImport = { _, _ -> DeviceFileImport("/workspace/inbox/x", 1) },
            helperConnected = { true },
            downloadList = { _, _ -> DeviceFilePage(emptyList()) },
            downloadSearch = { DeviceFileSearchResult(emptyList(), 0, false) },
            downloadImport = { _, _ -> DeviceFileImport("/workspace/inbox/x", 1) },
        )

        val updatedCloud = engine.updateDirectoryDescription(safCloud.path, "Shared team drive")
        assertEquals("Shared team drive", updatedCloud.description)
        assertEquals("Shared team drive", store.description(safCloud.path))

        val clearedCloud = engine.updateDirectoryDescription(safCloud.path, "")
        assertNull(clearedCloud.description)
        assertEquals("", store.description(safCloud.path))

        val updatedDl = engine.updateDirectoryDescription(FolderFiles.DOWNLOAD_PATH, "Temp downloads")
        assertEquals("Temp downloads", updatedDl.description)

        // Unknown root or subfolder is rejected.
        assertEquals("not_found", (runCatching { engine.updateDirectoryDescription("/folders/999999999999999999999999", "x") }.exceptionOrNull() as SandboxError).code)
        assertEquals("invalid_folder_path", (runCatching { engine.updateDirectoryDescription("${safInternal.path}/sub", "x") }.exceptionOrNull() as SandboxError).code)
    }

    @Test fun unsupportedSandboxHidesSafWhileKeepingDownloadWorking() = runTest {
        val store = newStore()
        store.setDownloadTopLevelEnabled(true)
        val engine = DeviceFilesEngine(
            store = store,
            safRoots = null,
            safList = null,
            safSearch = null,
            safImport = null,
            helperConnected = { true },
            downloadList = { _, _ -> DeviceFilePage(listOf(DeviceFileEntry("a.pdf", "${FolderFiles.DOWNLOAD_PATH}/a.pdf", false, 99))) },
            downloadSearch = { DeviceFileSearchResult(listOf(DeviceFileEntry("a.pdf", "${FolderFiles.DOWNLOAD_PATH}/a.pdf", false, 99)), 1, false) },
            downloadImport = { _, _ -> DeviceFileImport("/workspace/inbox/a.pdf", 99) },
        )

        val roots = engine.list(null, null, 100)
        assertEquals(listOf(FolderFiles.DOWNLOAD_PATH), roots.entries.map { it.path })
        assertEquals("folder_access_denied", (runCatching { engine.list(safInternal.path, null, 10) }.exceptionOrNull() as SandboxError).code)
        assertEquals("/workspace/inbox/a.pdf", engine.importFile("${FolderFiles.DOWNLOAD_PATH}/a.pdf", "ws").path)
    }
}
