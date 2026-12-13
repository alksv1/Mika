package com.wangzan101.mika.core.cap.devicefiles

import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.*
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DeviceFilesTest {
    private class Port : DeviceFilesPort {
        var listed: Triple<String?, String?, Int>? = null
        var imported: Pair<String, String>? = null
        var fail = false
        var query: DeviceFileSearchQuery? = null
        override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult {
            this.query = query
            return DeviceFileSearchResult(listOf(DeviceFileEntry("a.txt", "/sdcard/a.txt", false)), 12, true, "max_entries")
        }
        override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage {
            listed = Triple(path, cursor, limit)
            return DeviceFilePage(listOf(DeviceFileEntry("a.txt", "dir/a.txt", false, 3)), "next")
        }
        override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
            if (fail) throw SandboxError("denied", "Access denied", true)
            imported = path to workspace
            return DeviceFileImport("/workspace/inbox/a.txt", 3)
        }
    }
    private fun call(name: String, args: String) = Part.ToolCall("1", name, args)
    private fun spec(origin: RunOrigin = RunOrigin.Ui, attendance: Attendance = Attendance.Present, readOnly: Boolean = false, groupChat: Boolean = false) =
        RunSpec(RunId("test"), "test", "test", provenance = RunProvenance(origin, attendance, groupChat), readOnly = readOnly)

    @Test fun availabilityIsLimitedToOwnerTasks() {
        val port = Port()
        fun names(spec: RunSpec) = toolDispatcher(FakeScreen(), deviceFiles = port, runSpec = spec).definitions().map { it.name }
        assertFalse(toolDispatcher(FakeScreen()).definitions().any { it.name == "list_device_files" })
        assertTrue("list_device_files" in names(spec()))
        assertTrue("copy_device_file" in names(spec()))
        assertFalse("copy_device_file" in names(spec(readOnly = true)))
        for (origin in listOf(RunOrigin.Channel, RunOrigin.Trigger)) assertTrue("list_device_files" in names(spec(origin)))
        assertTrue("list_device_files" in names(spec(attendance = Attendance.Unattended)))
        assertFalse("list_device_files" in names(spec(RunOrigin.Mcp)))
        assertFalse("list_device_files" in names(spec(RunOrigin.Channel, groupChat = true)))
        val child = toolDispatcher(FakeScreen(), web = com.wangzan101.mika.core.cap.web.FakeWebPort(), deviceFiles = port, runSpec = spec(RunOrigin.Child))
        assertFalse(child.definitions().any { it.name == "list_device_files" })
    }

    @Test fun searchForwardsFiltersAndReportsTruncation() = runTest {
        val port = Port()
        val dispatcher = toolDispatcher(FakeScreen(), deviceFiles = port)
        val response = dispatcher.execute(call("search_device_files", """{"path":"/sdcard/docs","name":"report","extension":"pdf","modified_after":"1700000000000","max_depth":2,"max_entries":12,"timeout_ms":500}"""), ActionPass()).content
        assertEquals(DeviceFileSearchQuery("/sdcard/docs", "report", "pdf", 1700000000000, null, 2, 12, 500), port.query)
        assertEquals("true", response.getValue("truncated").jsonPrimitive.content)
        assertEquals("max_entries", response.getValue("reason").jsonPrimitive.content)
        assertEquals("/sdcard/a.txt", response.getValue("entries").jsonArray.single().jsonObject.getValue("path").jsonPrimitive.content)
    }

    @Test fun listAndImportForwardArgumentsAndErrors() = runTest {
        val port = Port()
        val dispatcher = toolDispatcher(FakeScreen(), deviceFiles = port, workspace = { "conversation" })
        val list = dispatcher.execute(call("list_device_files", """{"path":"dir","cursor":"a","limit":2}"""), ActionPass()).content
        assertEquals(Triple("dir", "a", 2), port.listed)
        assertEquals("next", list.getValue("nextCursor").jsonPrimitive.content)
        assertEquals("dir/a.txt", list.getValue("entries").jsonArray.single().jsonObject.getValue("path").jsonPrimitive.content)
        val copied = dispatcher.execute(call("copy_device_file", """{"path":"dir/a.txt"}"""), ActionPass()).content
        assertEquals("dir/a.txt" to "conversation", port.imported)
        assertEquals("/workspace/inbox/a.txt", copied.getValue("path").jsonPrimitive.content)
        port.fail = true
        val failure = dispatcher.execute(call("copy_device_file", """{"path":"bad"}"""), ActionPass()).content
        assertEquals("denied", failure.getValue("error").jsonPrimitive.content)
    }

    @Test fun listAndHintsExposeUnifiedMetadataFields() = runTest {
        val port = object : DeviceFilesPort {
            override suspend fun list(path: String?, cursor: String?, limit: Int) = DeviceFilePage(listOf(
                DeviceFileEntry("Mika", "/folders/a1b2", true, displayLocation = "/storage/emulated/0/Download/Mika", description = "Work files", writable = true),
                DeviceFileEntry("Mika", "/folders/c3d4", true, provider = "com.google.android.apps.docs.storage", writable = false),
            ), nextCursor = "Mika", truncated = true)
            override suspend fun importFile(path: String, workspace: String) = DeviceFileImport("/workspace/inbox/a.txt", 1)
            override suspend fun search(query: DeviceFileSearchQuery) = DeviceFileSearchResult(emptyList(), 0, false)
            override suspend fun listDirectoryHints() = listOf(
                DeviceDirectoryHint("/folders/a1b2", "Mika", "Work files", "user", "ok", displayLocation = "/storage/emulated/0/Download/Mika", writable = true, recursive = true),
                DeviceDirectoryHint("/folders/c3d4", "Mika", "", "user", "ok", provider = "com.google.android.apps.docs.storage", writable = false, recursive = true),
            )
        }
        val dispatcher = toolDispatcher(FakeScreen(), deviceFiles = port)
        val listResponse = dispatcher.execute(call("list_device_files", "{}"), ActionPass()).content
        assertEquals("Mika", listResponse["nextCursor"]?.jsonPrimitive?.content)
        assertEquals("true", listResponse["truncated"]?.jsonPrimitive?.content)
        val entries = listResponse.getValue("entries").jsonArray.map { it.jsonObject }
        assertEquals("/storage/emulated/0/Download/Mika", entries[0]["displayLocation"]?.jsonPrimitive?.content)
        assertEquals("Work files", entries[0]["description"]?.jsonPrimitive?.content)
        assertEquals("true", entries[0]["writable"]?.jsonPrimitive?.content)
        assertNull(entries[0]["provider"])
        assertNull(entries[1]["displayLocation"])
        assertEquals("com.google.android.apps.docs.storage", entries[1]["provider"]?.jsonPrimitive?.content)
        assertNull(entries[1]["description"])

        val hints = dispatcher.execute(call("list_device_directory_hints", "{}"), ActionPass()).content.getValue("directories").jsonArray.map { it.jsonObject }
        assertEquals("/storage/emulated/0/Download/Mika", hints[0]["displayLocation"]?.jsonPrimitive?.content)
        assertEquals("true", hints[0]["writable"]?.jsonPrimitive?.content)
        assertEquals("true", hints[0]["recursive"]?.jsonPrimitive?.content)
        assertEquals("com.google.android.apps.docs.storage", hints[1]["provider"]?.jsonPrimitive?.content)
    }
}
