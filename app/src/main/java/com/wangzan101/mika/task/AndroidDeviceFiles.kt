package com.wangzan101.mika.task

import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.AttachmentLimits
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFilePage
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilesPort
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** A search shares one deadline and two counters. Only explicit selections may contact remote providers. */
internal suspend fun searchDirectories(
    query: DeviceFileSearchQuery, roots: Map<String, Boolean>, now: () -> Long,
    search: suspend (DeviceFileSearchQuery) -> DeviceFileSearchResult,
): DeviceFileSearchResult {
    val deadline = now() + query.timeoutMs
    val requested = listOfNotNull(query.path) + query.paths
    val entries = linkedMapOf<String, DeviceFileEntry>()
    val searched = mutableListOf<String>()
    val skipped = mutableMapOf<String, String>()
    val failed = mutableMapOf<String, String>()
    var visited = 0
    var reason: String? = null
    for (path in requested.distinct().ifEmpty { roots.keys.toList() }) {
        if (requested.isEmpty() && roots[path] == false) {
            skipped[path] = "explicit_selection_required"
            continue
        }
        val root = try { "/folders/${FolderFiles.parts(path).first()}" } catch (_: SandboxError) { null }
        if (root == null || root !in roots) {
            failed[path] = "folder_access_denied"
            continue
        }
        val time = deadline - now()
        val exhausted = when {
            time <= 0 -> "timeout"
            visited >= query.maxEntries -> "max_entries"
            entries.size >= query.maxResults -> "max_results"
            else -> null
        }
        if (exhausted != null) {
            skipped[path] = exhausted
            reason = exhausted
            continue
        }
        val result = try {
            search(query.copy(path = path, paths = emptyList(), timeoutMs = time.toInt(),
                maxEntries = query.maxEntries - visited, maxResults = query.maxResults - entries.size))
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            failed[path] = (e as? SandboxError)?.code ?: "folder_io"
            continue
        }
        visited += result.visited
        if (result.failed.isNotEmpty()) {
            failed.putAll(result.failed)
            continue
        }
        searched += path
        for (item in result.entries) entries.putIfAbsent(item.identity, item)
        if (result.truncated) reason = result.reason ?: "incomplete"
    }
    return DeviceFileSearchResult(entries.values.toList(), visited, reason != null, reason, searched, skipped, failed)
}

/** Page roots by identifier so grants with identical display names stay distinct. */
internal fun rootPage(grants: List<DeviceFileEntry>, downloadAvailable: Boolean, cursor: String?, limit: Int,
    description: (String) -> String,
): DeviceFilePage {
    val roots = if (downloadAvailable) grants + DeviceFileEntry("Download", FolderFiles.DOWNLOAD, true,
        displayLocation = "Download") else grants
    val remaining = roots.filter { cursor == null || it.path > cursor }.sortedBy { it.path }
    val page = remaining.take(limit).map { it.copy(description = description(it.path)) }
    return DeviceFilePage(page, if (remaining.size > limit) page.last().path else null)
}

internal class AndroidDeviceFiles(
    private val hub: HelperHub,
    private val directoryStore: DeviceDirectoryStore,
    private val copies: DeviceWorkspaceImports,
    private val folders: GrantedFolderFiles? = null,
) : DeviceFilesPort {
    constructor(hub: HelperHub, dirs: SandboxDirs, sandbox: AndroidSandbox, directoryStore: DeviceDirectoryStore,
        imports: DeviceImportStore, resolveWorkspace: (String) -> WorkspaceKey = WorkspaceKey::parse,
        conversationIdFor: (String) -> String = { it },
        limits: () -> AttachmentLimits = { AttachmentLimits.DEFAULT },
        folders: GrantedFolderFiles? = null,
    ) : this(hub, directoryStore, DeviceWorkspaceImports(dirs, sandbox::freeBytes, imports, resolveWorkspace, conversationIdFor, limits), folders)

    private val downloadAvailable get() = directoryStore.download().enabled && hub.shell.value != null
    override val available get() = folders != null || downloadAvailable

    private fun requireDownload() {
        if (!downloadAvailable)
            throw failure("device_access_denied", "Download is unavailable. Check the folder setting and helper connection.")
    }

    private fun granted() = folders ?: throw failure("folder_access_denied", "Folder access is unavailable for this task.")

    override suspend fun updateDirectoryDescription(path: String, description: String): String = withContext(Dispatchers.IO) {
        if (path == FolderFiles.DOWNLOAD) requireDownload() else granted().requireRoot(path)
        try { directoryStore.updateDescription(path, description) }
        catch (_: IllegalStateException) { throw failure("save_failed", "Could not save the description.") }
    }

    override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage = withContext(Dispatchers.IO) {
        val count = limit.coerceIn(1, 128)
        if (path == null || path == "/folders") {
            val roots = folders?.grants().orEmpty().filter { it.available }.map { grant ->
                DeviceFileEntry(grant.name, grant.path, true, writable = grant.writable,
                    displayLocation = grant.displayLocation, recursive = true)
            }
            return@withContext rootPage(roots, downloadAvailable, cursor, count, directoryStore::description)
        }
        if (path != FolderFiles.DOWNLOAD) return@withContext granted().list(path, cursor, count)
        requireDownload()
        val reply = callHelper { hub.listFiles(cursor, count) }
        requireOk(reply)
        DeviceFilePage(downloadEntries(reply), reply.getString("next"))
    }

    private fun downloadEntries(reply: Bundle): List<DeviceFileEntry> {
        val names = reply.getStringArrayList("names") ?: throw failure("helper_error", "Missing file list.")
        val sizes = reply.getLongArray("sizes")
        val modified = reply.getLongArray("modified")
        return names.mapIndexed { i, name ->
            DeviceFileEntry(name, "${FolderFiles.DOWNLOAD}/$name", false, sizes?.getOrNull(i), modified?.getOrNull(i))
        }
    }

    override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult = withContext(Dispatchers.IO) {
        val roots = folders?.roots().orEmpty().toMutableMap()
        if (directoryStore.download().enabled) roots[FolderFiles.DOWNLOAD] = true
        searchDirectories(query, roots, android.os.SystemClock::elapsedRealtime) { scope ->
            if (scope.path != FolderFiles.DOWNLOAD) return@searchDirectories granted().search(scope)
            requireDownload()
            val reply = callHelper { hub.searchFiles(scope.name, scope.extension, scope.modifiedAfter ?: -1,
                scope.modifiedBefore ?: -1, scope.maxResults, scope.maxEntries, scope.timeoutMs) }
            val reason = reply.getString("reason")
            val status = reply.getString("status") ?: "helper_error"
            if (status != "ok") DeviceFileSearchResult(emptyList(), reply.getInt("visited"), false,
                failed = mapOf(FolderFiles.DOWNLOAD to status))
            else DeviceFileSearchResult(downloadEntries(reply), reply.getInt("visited"), reason != null, reason)
        }
    }

    override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
        val parts = FolderFiles.parts(path)
        if (!path.startsWith("${FolderFiles.DOWNLOAD}/")) return copies.fromFolder(path, workspace, granted()::openForImport)
        if (parts.size != 2) throw failure("device_access_denied", "Select a file directly in Download.")
        return copies.fromHelper(path, workspace) {
            requireDownload()
            val response = callHelper { hub.openFile(parts.last()) }
            requireOk(response)
            @Suppress("DEPRECATION")
            response.getParcelable<ParcelFileDescriptor>("fd")
                ?: throw failure("helper_error", "Phone helper did not return a file.")
        }
    }

    companion object {
        /** Remove any leftover staging directory left by builds that used staged hard links. */
        suspend fun cleanupStaging(dirs: SandboxDirs) = withContext(Dispatchers.IO) {
            File(dirs.root.parentFile, "device-import-staging").takeIf { it.exists() }?.deleteRecursively()
        }
    }

    private fun requireOk(response: Bundle) {
        val status = response.getString("status") ?: "helper_error"
        if (status != "ok") throw failure(status, "Could not access the device file ($status).")
    }

    private inline fun <T> callHelper(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        throw failure("helper_unavailable", "Phone helper is unavailable. Reconnect it and try again.")
    }

    private fun failure(code: String, message: String) = SandboxError(code, message, recoverable = true)
}
