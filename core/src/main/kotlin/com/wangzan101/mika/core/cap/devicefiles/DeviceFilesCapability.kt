package com.wangzan101.mika.core.cap.devicefiles

import com.wangzan101.mika.core.capability.Capability
import com.wangzan101.mika.core.capability.CapabilityKey
import com.wangzan101.mika.core.capability.CapabilityStatus
import com.wangzan101.mika.core.capability.PromptEnv
import com.wangzan101.mika.core.prompt.Prompts
import com.wangzan101.mika.core.tool.*
import com.wangzan101.mika.core.workspace.DeviceDirectoryIssue
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.serialization.json.*
import java.io.IOException

internal const val DEVICE_FILES = "device_files"

internal class DeviceFilesCapability(val port: DeviceFilesPort, val workspace: () -> String) : Capability {
    override val id = DEVICE_FILES
    override fun status() = CapabilityStatus.Available
    override fun tools(): List<AgentTool> = DeviceFilesGroup.tools
    override fun onTaskStart(ctx: ToolContext) { ctx[KEY] = this }
    override fun sections(env: PromptEnv): List<String> =
        if (env.isOpen(id) && tools().any { it.name in env.offered }) listOf(env.gate(Prompts.capability(id))) else emptyList()
    companion object { val KEY = CapabilityKey<DeviceFilesCapability>(DEVICE_FILES) }
}

internal interface DeviceFileTool : AgentTool {
    override val capability get() = DEVICE_FILES
    override val offScreen get() = true
    override fun available(ctx: ToolContext) = ctx[DeviceFilesCapability.KEY] != null
}

internal suspend fun guardDeviceFiles(block: suspend () -> ToolExecution): ToolExecution = try { block() }
catch (e: SandboxError) { fail(e.code, e.message ?: e.code, e.recoverable) }
catch (e: SecurityException) { fail("device_access_denied", "Device file access was denied.") }
catch (e: IOException) { fail("device_file_io", "Could not access or copy the file.") }

private fun entryJson(e: DeviceFileEntry) = buildJsonObject {
    put("name", e.name)
    put("path", e.path)
    put("isDirectory", e.isDirectory)
    e.size?.let { put("size", it) }
    e.modifiedAt?.let { put("modifiedAt", it) }
    e.description?.takeIf { it.isNotBlank() }?.let { put("description", it) }
    e.displayLocation?.let { put("displayLocation", it) }
    e.provider?.let { put("provider", it) }
    e.readable?.let { put("readable", it) }
    e.writable?.let { put("writable", it) }
    e.recursive?.let { put("recursive", it) }
    e.remote?.let { put("remote", it) }
}

private fun issueJson(i: DeviceDirectoryIssue) = buildJsonObject {
    put("path", i.path)
    put("reason", i.reason)
    i.name?.let { put("name", it) }
    i.displayLocation?.let { put("displayLocation", it) }
    i.provider?.let { put("provider", it) }
}

private object ListDeviceFiles : DeviceFileTool {
    override val verb = Verb.ListDeviceFiles
    override val label = "查看设备文件"
    override val risk = Risk.Read
    override val def = ToolDef("list_device_files", Prompts.tool("list_device_files"), mapOf(
        "path" to str("Directory identifier from a previous listing; omit or pass /folders to list available device folders."),
        "cursor" to str("Cursor returned by the preceding listing."),
        "limit" to int("Maximum entries, 1-100 (default 100).", 1, 100),
    ), emptyList())
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = guardDeviceFiles {
        val rawPath = a.str("path", max = 4096)?.trimEnd('/')
        val path = rawPath?.takeUnless { it.isEmpty() || it == "/folders" }
        val cursor = a.str("cursor", max = 4096)
        val limit = a.int("limit", 1, 100) ?: 100
        val page = ctx[DeviceFilesCapability.KEY]!!.port.list(path, cursor, limit)
        ToolExecution(buildJsonObject {
            put("ok", true)
            put("entries", JsonArray(page.entries.map(::entryJson)))
            put("truncated", page.truncated || page.nextCursor != null)
            page.nextCursor?.let { put("nextCursor", it) }
            page.reason?.let { put("reason", it) }
            if (page.unavailable.isNotEmpty()) put("unavailable", JsonArray(page.unavailable.map(::issueJson)))
            if (path == null && page.entries.isEmpty() && page.unavailable.isEmpty()) {
                put("hint", "No device folders are authorized. Ask the user to add folders in Mika settings > Phone control > Device folders.")
            }
        }, followUpTools = if (page.entries.isNotEmpty()) listOf(Verb.ReadFile) else emptyList())
    }
}

private object SearchDeviceFiles : DeviceFileTool {
    override val verb = Verb.SearchDeviceFiles
    override val label = "搜索设备文件"
    override val risk = Risk.Read
    override val def = ToolDef("search_device_files", Prompts.tool("search_device_files"), mapOf(
        "path" to str("Single directory identifier to search. Omit both path and paths to search all available local folders."),
        "paths" to strArray("Multiple directory identifiers to search, at most 32.", 32),
        "name" to str("Case-insensitive filename substring."),
        "extension" to str("File extension, with or without a leading dot."),
        "modified_after" to str("Inclusive Unix timestamp in milliseconds."),
        "modified_before" to str("Inclusive Unix timestamp in milliseconds."),
        "max_depth" to int("Maximum directory depth, 0-10 (default 3).", 0, 10),
        "max_entries" to int("Shared maximum visited entries across searched directories, 1-5000 (default 1000).", 1, 5000),
        "max_results" to int("Shared maximum matching results, 1-100 (default 100).", 1, 100),
        "timeout_ms" to int("Shared time budget in milliseconds, 1-5000 (default 2000).", 1, 5000),
    ), emptyList())
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = guardDeviceFiles {
        fun timestamp(key: String): Long? = a.str(key, max = 19)?.let {
            it.toLongOrNull()?.takeIf { n -> n >= 0 } ?: throw SandboxError("invalid", "Invalid timestamp.", true)
        }
        val single = a.str("path", max = 4096)
        val multiple = a.strList("paths", min = 1, max = 32, itemMax = 4096).orEmpty()
        val rawTargets = (listOfNotNull(single) + multiple).map { it.trimEnd('/') }.distinct()
        val targets = if (rawTargets.isEmpty() || rawTargets == listOf("/folders")) emptyList() else rawTargets
        val query = DeviceFileSearchQuery(
            paths = targets,
            name = a.str("name", max = 255),
            extension = a.str("extension", max = 255),
            modifiedAfter = timestamp("modified_after"),
            modifiedBefore = timestamp("modified_before"),
            maxDepth = a.int("max_depth", 0, 10) ?: 3,
            maxEntries = a.int("max_entries", 1, 5000) ?: 1000,
            timeoutMs = a.int("timeout_ms", 1, 5000) ?: 2000,
            maxResults = a.int("max_results", 1, 100) ?: 100,
        )
        val result = ctx[DeviceFilesCapability.KEY]!!.port.search(query)
        ToolExecution(buildJsonObject {
            put("ok", true)
            put("visited", result.visited)
            put("truncated", result.truncated)
            result.reason?.let { put("reason", it) }
            put("searched", JsonArray(result.searched.map(::JsonPrimitive)))
            if (result.skipped.isNotEmpty()) put("skipped", JsonArray(result.skipped.map(::issueJson)))
            if (result.failed.isNotEmpty()) put("failed", JsonArray(result.failed.map(::issueJson)))
            put("entries", JsonArray(result.entries.map { e ->
                buildJsonObject {
                    put("name", e.name)
                    put("path", e.path)
                    if (e.isDirectory) put("isDirectory", true)
                    e.size?.let { put("size", it) }
                    e.modifiedAt?.let { put("modifiedAt", it) }
                }
            }))
        }, followUpTools = if (result.entries.isNotEmpty()) listOf(Verb.ReadFile) else emptyList())
    }
}

private object CopyDeviceFile : DeviceFileTool {
    override val verb = Verb.CopyDeviceFile
    override val label = "复制设备文件"
    override val risk = Risk.Write
    override val logged = true
    override val wideTarget = true
    override val def = ToolDef("copy_device_file", Prompts.tool("copy_device_file"), mapOf(
        "path" to str("File identifier returned by list_device_files or search_device_files."),
    ), listOf("path"))
    override fun logTarget(o: JsonObject, r: ToolExecution, ctx: ToolContext) = o.argStr("path")
    override suspend fun execute(a: Args, ctx: ToolContext): ToolExecution = guardDeviceFiles {
        val source = a.str("path", max = 4096)!!
        val cap = ctx[DeviceFilesCapability.KEY]!!
        val imported = cap.port.importFile(source, cap.workspace())
        ToolExecution(buildJsonObject {
            put("ok", true)
            put("path", imported.path)
            put("bytesCopied", imported.size)
        }, followUpTools = listOf(Verb.ReadFile))
    }
}

private object UpdateDirectoryDescription : DeviceFileTool {
    override val verb = Verb.UpdateDeviceDirectoryDescription
    override val risk = Risk.Write
    override val def = ToolDef("update_device_directory_description", Prompts.tool("update_device_directory_description"), mapOf(
        "path" to str("Root directory identifier from list_device_files."),
        "description" to str("Short directory description; pass an empty string to clear it."),
    ), listOf("path", "description"))
    override suspend fun execute(a: Args, ctx: ToolContext) = guardDeviceFiles {
        val updated = ctx[DeviceFilesCapability.KEY]!!.port.updateDirectoryDescription(
            a.str("path", max = 4096)!!,
            a.str("description", min = 0, max = 500)!!,
        )
        ToolExecution(buildJsonObject {
            put("ok", true)
            put("directory", entryJson(updated))
        })
    }
}

internal object DeviceFilesGroup {
    val tools: List<AgentTool> = listOf(ListDeviceFiles, SearchDeviceFiles, CopyDeviceFile, UpdateDirectoryDescription)
}
