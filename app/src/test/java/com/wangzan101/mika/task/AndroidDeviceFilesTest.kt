package com.wangzan101.mika.task

import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class AndroidDeviceFilesTest {
    private val query = DeviceFileSearchQuery(null, null, null, null, null, 3, 20, 500)
    private val roots = mapOf("/folders/a" to true, "/folders/b" to true, "/folders/cloud" to false)

    @Test fun disconnectRemovesOnlyDownloadAndSameNameRootsKeepTheirDescriptions() {
        val grants = listOf(DeviceFileEntry("Notes", "/folders/a", true), DeviceFileEntry("Notes", "/folders/b", true))
        val first = rootPage(grants, true, null, 1) { "About $it" }
        assertEquals("About /folders/a", first.entries.single().description)
        val rest = rootPage(grants, false, first.nextCursor, 10) { "About $it" }
        assertEquals("About /folders/b", rest.entries.single().description)
        assertNull(rest.nextCursor)
        val connected = rootPage(grants, true, null, 10) { "About $it" }
        assertEquals("About /folders/download", connected.entries.last().description)
        assertFalse(connected.entries.last().recursive || connected.entries.last().writable)
    }

    @Test fun unsupportedAndRestrictedSandboxesExcludeTreeGrants() {
        assertFalse(allowsFolderGrants(SandboxStatus.Unsupported("unsupported"), null))
        assertFalse(allowsFolderGrants(SandboxStatus.Ready(false), setOf("device_files")))
        assertTrue(allowsFolderGrants(SandboxStatus.NotInstalled, null))
    }

    @Test fun revokedGrantCannotFallBackToDownloadOrAnotherGrant() = runTest {
        val result = searchDirectories(query.copy(path = "/folders/removed/notes"),
            roots + ("/folders/download" to true), { 0L }) { error("unexpected read") }
        assertEquals("folder_access_denied", result.failed["/folders/removed/notes"])
        assertTrue(result.searched.isEmpty())
    }

    @Test fun sharedBudgetsDeduplicateOverlappingGrantsAndSkipRemoteProviders() = runTest {
        var time = 0L
        val result = searchDirectories(query, roots, { time }) { scope ->
            if (scope.path == "/folders/b") {
                assertEquals(10, scope.maxEntries)
                assertEquals(99, scope.maxResults)
                assertEquals(300, scope.timeoutMs)
            }
            time += 200
            val file = DeviceFileEntry("same.txt", "${scope.path}/same.txt", false, identity = "provider:123")
            DeviceFileSearchResult(listOf(file), 10, false)
        }
        assertEquals(listOf("/folders/a", "/folders/b"), result.searched)
        assertEquals("explicit_selection_required", result.skipped["/folders/cloud"])
        assertEquals(1, result.entries.size)
        assertEquals(20, result.visited)
    }

    @Test fun explicitRemoteSearchReportsRevokedFolderAndRemainingScope() = runTest {
        val request = query.copy(paths = listOf("/folders/a", "/folders/cloud", "/folders/b"))
        val result = searchDirectories(request, roots, { 0L }) { scope ->
            if (scope.path == "/folders/a") throw SandboxError("folder_access_denied", "Revoked", true)
            DeviceFileSearchResult(emptyList(), 20, true, "max_entries")
        }
        assertEquals("folder_access_denied", result.failed["/folders/a"])
        assertEquals(listOf("/folders/cloud"), result.searched)
        assertTrue(result.truncated)
        assertEquals("max_entries", result.skipped["/folders/b"])
    }
}
