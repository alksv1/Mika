package com.wangzan101.mika.core.cap.devicefiles

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.*
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.workspace.DeviceDirectoryIssue
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class DeviceFilesTest {
    private class Port : DeviceFilesPort {
        var listed: Triple<String?, String?, Int>? = null
        var imported: Pair<String, String>? = null
        var updatedDesc: Pair<String, String>? = null
        var fail = false
        var query: DeviceFileSearchQuery? = null

        override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult {
            this.query = query
            return DeviceFileSearchResult(
                entries = listOf(DeviceFileEntry("a.txt", "/folders/docs/a.txt", false, size = 42, modifiedAt = 1700000000000)),
                visited = 12,
                truncated = true,
                reason = "max_entries",
                searched = query.paths.ifEmpty { listOf("/folders/docs") },
                skipped = listOf(DeviceDirectoryIssue("/folders/cloud", "remote_provider", name = "Drive", provider = "Google Drive")),
                failed = listOf(DeviceDirectoryIssue("/folders/download", "helper_unavailable", name = "Download")),
            )
        }

        override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage {
            listed = Triple(path, cursor, limit)
            if (path == null) {
                return DeviceFilePage(
                    entries = listOf(
                        DeviceFileEntry(
                            name = "Notes", path = "/folders/notes", isDirectory = true,
                            description = "Study notes", displayLocation = "/storage/emulated/0/Documents/Notes",
                            readable = true, writable = true, recursive = true, remote = false,
                        ),
                    ),
                    unavailable = listOf(DeviceDirectoryIssue("/folders/download", "helper_unavailable", name = "Download")),
                )
            }
            return DeviceFilePage(
                entries = listOf(DeviceFileEntry("a.txt", "$path/a.txt", false, 3, 1700000000000)),
                nextCursor = "a.txt",
                truncated = true,
            )
        }

        override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
            if (fail) throw SandboxError("denied", "Access denied", true)
            imported = path to workspace
            return DeviceFileImport("/workspace/inbox/a.txt", 3)
        }

        override suspend fun updateDirectoryDescription(path: String, description: String): DeviceFileEntry {
            updatedDesc = path to description
            return DeviceFileEntry(
                name = "Notes", path = path, isDirectory = true,
                description = description.takeIf { it.isNotBlank() },
                readable = true, writable = true, recursive = true,
            )
        }
    }

    private fun call(name: String, args: String) = Part.ToolCall("1", name, args)
    private fun spec(origin: RunOrigin = RunOrigin.Ui, attendance: Attendance = Attendance.Present, readOnly: Boolean = false, groupChat: Boolean = false) =
        RunSpec(RunId("test"), "test", "test", provenance = RunProvenance(origin, attendance, groupChat), readOnly = readOnly)

    @Test fun availabilityIsLimitedToOwnerTasksAndExposesOnlyFourUnifiedTools() {
        val port = Port()
        fun names(spec: RunSpec) = toolDispatcher(FakeScreen(), deviceFiles = port, runSpec = spec).definitions().map { it.name }
        assertFalse(toolDispatcher(FakeScreen()).definitions().any { it.name == "list_device_files" })
        val ownerNames = names(spec())
        assertTrue(listOf("list_device_files", "search_device_files", "copy_device_file", "update_device_directory_description").all { it in ownerNames })
        assertFalse("list_folder_files" in ownerNames)
        assertFalse("list_device_directory_hints" in ownerNames)
        assertFalse("copy_device_file" in names(spec(readOnly = true)))
        assertFalse("update_device_directory_description" in names(spec(readOnly = true)))
        assertTrue("list_device_files" in names(spec(readOnly = true)))
        assertTrue("search_device_files" in names(spec(readOnly = true)))
        for (origin in listOf(RunOrigin.Channel, RunOrigin.Trigger)) assertTrue("list_device_files" in names(spec(origin)))
        assertTrue("list_device_files" in names(spec(attendance = Attendance.Unattended)))
        assertFalse("list_device_files" in names(spec(RunOrigin.Mcp)))
        assertFalse("list_device_files" in names(spec(RunOrigin.Channel, groupChat = true)))
        val child = toolDispatcher(FakeScreen(), web = com.wangzan101.mika.core.cap.web.FakeWebPort(), deviceFiles = port, runSpec = spec(RunOrigin.Child))
        assertFalse(child.definitions().any { it.name == "list_device_files" })
    }

    @Test fun searchForwardsSingleMultiAndGlobalTargetsAndReportsScopeAndIssues() = runTest {
        val port = Port()
        val dispatcher = toolDispatcher(FakeScreen(), deviceFiles = port)

        val single = dispatcher.execute(call("search_device_files", """{"path":"/folders/docs","name":"report","extension":"pdf","modified_after":"1700000000000","max_depth":2,"max_entries":12,"max_results":25,"timeout_ms":500}"""), ActionPass()).content
        assertEquals(DeviceFileSearchQuery(listOf("/folders/docs"), "report", "pdf", 1700000000000, null, 2, 12, 500, false, 25), port.query)
        assertTrue(single.getValue("truncated").jsonPrimitive.boolean)
        assertEquals("max_entries", single.getValue("reason").jsonPrimitive.content)
        assertEquals(listOf("/folders/docs"), single.getValue("searched").jsonArray.map { it.jsonPrimitive.content })
        assertEquals("remote_provider", single.getValue("skipped").jsonArray.single().jsonObject.getValue("reason").jsonPrimitive.content)
        assertEquals("helper_unavailable", single.getValue("failed").jsonArray.single().jsonObject.getValue("reason").jsonPrimitive.content)

        dispatcher.execute(call("search_device_files", """{"paths":["/folders/a","/folders/b/","/folders/a"],"name":"x"}"""), ActionPass())
        assertEquals(listOf("/folders/a", "/folders/b"), port.query?.paths)

        dispatcher.execute(call("search_device_files", """{"name":"x"}"""), ActionPass())
        assertEquals(emptyList<String>(), port.query?.paths)

        dispatcher.execute(call("search_device_files", """{"path":"/folders","name":"x"}"""), ActionPass())
        assertEquals(emptyList<String>(), port.query?.paths)
    }

    @Test fun listNormalizesRootReturnsMetadataAndUpdateAllowsClearingDescription() = runTest {
        val port = Port()
        val dispatcher = toolDispatcher(FakeScreen(), deviceFiles = port, workspace = { "conversation" })

        val roots = dispatcher.execute(call("list_device_files", """{"path":"/folders"}"""), ActionPass()).content
        assertEquals(Triple(null, null, 100), port.listed)
        val root = roots.getValue("entries").jsonArray.single().jsonObject
        assertEquals("/folders/notes", root.getValue("path").jsonPrimitive.content)
        assertEquals("Study notes", root.getValue("description").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), root["writable"])
        assertEquals(JsonPrimitive(true), root["recursive"])
        assertEquals("/folders/download", roots.getValue("unavailable").jsonArray.single().jsonObject.getValue("path").jsonPrimitive.content)

        val list = dispatcher.execute(call("list_device_files", """{"path":"/folders/notes","cursor":"a","limit":2}"""), ActionPass()).content
        assertEquals(Triple("/folders/notes", "a", 2), port.listed)
        assertEquals("a.txt", list.getValue("nextCursor").jsonPrimitive.content)
        assertEquals(JsonPrimitive(true), list["truncated"])

        val cleared = dispatcher.execute(call("update_device_directory_description", """{"path":"/folders/notes","description":""}"""), ActionPass()).content
        assertEquals("/folders/notes" to "", port.updatedDesc)
        assertEquals(JsonPrimitive(true), cleared["ok"])
        assertNull(cleared.getValue("directory").jsonObject["description"])

        val copied = dispatcher.execute(call("copy_device_file", """{"path":"/folders/notes/a.txt"}"""), ActionPass()).content
        assertEquals("/folders/notes/a.txt" to "conversation", port.imported)
        assertEquals("/workspace/inbox/a.txt", copied.getValue("path").jsonPrimitive.content)
        port.fail = true
        val failure = dispatcher.execute(call("copy_device_file", """{"path":"/folders/bad/a.txt"}"""), ActionPass()).content
        assertEquals("denied", failure.getValue("error").jsonPrimitive.content)
    }
}
