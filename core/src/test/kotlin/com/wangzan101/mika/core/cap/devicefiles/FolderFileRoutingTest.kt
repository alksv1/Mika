package com.wangzan101.mika.core.cap.devicefiles

import com.wangzan101.mika.core.assembly.toolDispatcher
import com.wangzan101.mika.core.cap.sandbox.FakeSandbox
import com.wangzan101.mika.core.cap.sandbox.FolderEntry
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderPage
import com.wangzan101.mika.core.cap.sandbox.SandboxPort
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.cap.web.FakeWebPort
import com.wangzan101.mika.core.model.Part
import com.wangzan101.mika.core.run.Attendance
import com.wangzan101.mika.core.run.RunId
import com.wangzan101.mika.core.run.RunOrigin
import com.wangzan101.mika.core.run.RunProvenance
import com.wangzan101.mika.core.run.RunSpec
import com.wangzan101.mika.core.tool.ActionPass
import com.wangzan101.mika.core.tool.FakeScreen
import com.wangzan101.mika.core.tool.ToolDispatcher
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class FolderFileRoutingTest {
    private val fake = FakeSandbox()
    private val safRoot = "/folders/a1b2c3d4e5f6a1b2c3d4e5f6"
    private val downloadRoot = FolderFiles.DOWNLOAD_PATH
    private var safRevoked = false

    private val folders = object : FolderFiles {
        var text = "Notes from SAF".toByteArray()
        override fun list(path: String?, cursor: String?, limit: Int): FolderPage =
            FolderPage(listOf(FolderEntry(safRoot, "Notes", true, true)))

        override fun read(path: String): ByteArray {
            if (safRevoked) throw SandboxError("folder_access_denied", "Grant revoked", true)
            return text
        }

        override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray {
            if (safRevoked) throw SandboxError("folder_access_denied", "Grant revoked", true)
            text = if (append) text + content else content
            return text
        }
    }
    private val sandbox = object : SandboxPort by fake { override val folderFiles = folders }

    private val port = object : DeviceFilesPort {
        var lastQuery: DeviceFileSearchQuery? = null
        var imported: Pair<String, String>? = null
        override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage = when (path) {
            null -> DeviceFilePage(listOf(
                DeviceFileEntry("Notes", safRoot, true, readable = true, writable = true, recursive = true),
                DeviceFileEntry("Download", downloadRoot, true, readable = true, writable = false, recursive = false),
            ))
            safRoot -> {
                if (safRevoked) throw SandboxError("folder_access_denied", "Grant revoked", true)
                DeviceFilePage(listOf(DeviceFileEntry("note.txt", "$safRoot/note.txt", false, 14)))
            }
            downloadRoot -> DeviceFilePage(listOf(DeviceFileEntry("bill.pdf", "$downloadRoot/bill.pdf", false, 12)))
            else -> throw SandboxError("folder_access_denied", "Unknown folder", true)
        }

        override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult {
            lastQuery = query
            if (safRevoked && query.paths.singleOrNull()?.startsWith(safRoot) == true) {
                throw SandboxError("folder_access_denied", "Grant revoked", true)
            }
            val target = query.paths.firstOrNull() ?: downloadRoot
            return DeviceFileSearchResult(
                entries = listOf(DeviceFileEntry("bill.pdf", "$target/bill.pdf", false)),
                visited = 1,
                truncated = false,
                searched = listOf(target),
            )
        }

        override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
            if (safRevoked && path.startsWith(safRoot)) throw SandboxError("folder_access_denied", "Grant revoked", true)
            imported = path to workspace
            return DeviceFileImport("/workspace/inbox/${path.substringAfterLast('/')}", 14)
        }
    }

    private fun dispatcher(
        withSandbox: Boolean = true,
        withDeviceFiles: Boolean = true,
        capabilities: Set<String>? = null,
        origin: RunOrigin = RunOrigin.Ui,
        attendance: Attendance = Attendance.Present,
        readOnly: Boolean = false,
        groupChat: Boolean = false,
    ) = toolDispatcher(
        FakeScreen(), web = FakeWebPort(), sandbox = if (withSandbox) sandbox else null,
        deviceFiles = if (withDeviceFiles) port else null,
        workspace = { "notes" },
        runSpec = RunSpec(RunId("files"), "files", "notes", provenance = RunProvenance(origin, attendance, groupChat),
            capabilities = capabilities, readOnly = readOnly),
    )

    private suspend fun ToolDispatcher.call(name: String, args: String = "{}") =
        execute(Part.ToolCall("1", name, args), ActionPass()).content

    private fun JsonObject.paths() = getValue("entries").jsonArray.map { it.jsonObject.getValue("path").jsonPrimitive.content }

    @Test fun unifiedToolsRegisterOnceAndOpenSandboxFileToolsOnDiscovery() = runTest {
        val tools = dispatcher()
        val offered = tools.offeredNow().map { it.name }
        assertTrue("list_device_files" in offered)
        assertTrue("search_device_files" in offered)
        assertTrue("copy_device_file" in offered)
        assertTrue("update_device_directory_description" in offered)
        assertFalse("list_folder_files" in offered)
        assertFalse("list_device_directory_hints" in offered)
        assertFalse("read_file" in offered)

        assertEquals(listOf(safRoot, downloadRoot), tools.call("list_device_files").paths())
        assertTrue("read_file" in tools.offeredNow().map { it.name })
    }

    @Test fun restrictedRunsCannotReachDeviceFilesOrFolderPaths() = runTest {
        val denied = listOf(RunOrigin.Mcp, RunOrigin.Child).map { dispatcher(origin = it) } +
            dispatcher(origin = RunOrigin.Channel, groupChat = true)
        for (owner in listOf(dispatcher(origin = RunOrigin.Channel), dispatcher(origin = RunOrigin.Trigger, attendance = Attendance.Unattended))) {
            assertTrue(owner.definitions().any { it.name == "list_device_files" })
            assertTrue(owner.definitions().any { it.name == "search_device_files" })
        }
        for (tools in denied) {
            val names = tools.definitions().map { it.name }
            for (name in listOf("list_device_files", "search_device_files", "copy_device_file", "update_device_directory_description")) {
                assertFalse(name in names)
                assertEquals(JsonPrimitive(false), tools.call(name, """{"path":"$safRoot"}""")["ok"])
            }
            for (path in listOf("$safRoot/note.txt", "$downloadRoot/bill.pdf")) {
                assertEquals(JsonPrimitive(false), tools.call("read_file", """{"path":"$path"}""")["ok"])
                assertEquals(JsonPrimitive(false), tools.call("write_file", """{"path":"$path","content":"x"}""")["ok"])
            }
        }
    }

    @Test fun downloadPathsPromptImportInsteadOfDirectGenericReadOrWrite() = runTest {
        val tools = dispatcher()
        val read = tools.call("read_file", """{"path":"$downloadRoot/bill.txt"}""")
        assertEquals(JsonPrimitive("download_import_required"), read["error"])
        assertTrue(read["message"]!!.jsonPrimitive.content.contains("copy_device_file"))

        val write = tools.call("write_file", """{"path":"$downloadRoot/bill.txt","content":"x"}""")
        assertEquals(JsonPrimitive("download_read_only"), write["error"])

        val edit = tools.call("edit_file", """{"path":"$downloadRoot/bill.txt","old":"a","new":"b"}""")
        assertEquals(JsonPrimitive("download_read_only"), edit["error"])

        fake.workspaceDir("notes").resolve("out.txt").writeText("hi")
        val share = tools.call("share_file", """{"path":"/workspace/out.txt","folderPath":"$downloadRoot/out.txt"}""")
        assertEquals(JsonPrimitive("download_read_only"), share["error"])
    }

    @Test fun unsupportedSandboxDisablesSafReadWriteWhileKeepingDeviceFilesTools() = runTest {
        fake.status = SandboxStatus.Unsupported("unsupported")
        val tools = dispatcher()
        assertFalse(tools.definitions().any { it.name == "read_file" })
        assertTrue(tools.definitions().any { it.name == "list_device_files" })
        assertEquals(listOf("$downloadRoot/bill.pdf"), tools.call("search_device_files", """{"path":"$downloadRoot"}""").paths())
        val copied = tools.call("copy_device_file", """{"path":"$downloadRoot/bill.pdf"}""")
        assertEquals(JsonPrimitive(true), copied["ok"])
        assertEquals("$downloadRoot/bill.pdf" to "notes", port.imported)
    }

    @Test fun allowlistCanRestrictDeviceFilesIndependentlyFromSandbox() = runTest {
        val sandboxOnly = dispatcher(capabilities = setOf("web", "sandbox"))
        assertFalse(sandboxOnly.definitions().any { it.name == "list_device_files" })
        assertEquals(JsonPrimitive(false), sandboxOnly.call("search_device_files", """{"path":"$safRoot"}""")["ok"])

        val filesOnly = dispatcher(capabilities = setOf("web", "device_files"))
        assertTrue(filesOnly.definitions().any { it.name == "list_device_files" })
        assertFalse(filesOnly.definitions().any { it.name == "read_file" })
    }
}
