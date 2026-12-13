package com.wangzan101.mika.task

import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.AttachmentLimits
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilePage
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilesPort
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderPage
import com.wangzan101.mika.core.workspace.DeviceDirectoryIssue
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.settings.DeviceDirectoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException

/** Live SAF grant snapshot consumed by [DeviceFilesEngine] without Android URI dependencies. */
internal data class SafRoot(
    val path: String,
    val name: String,
    val available: Boolean,
    val canCreate: Boolean,
    val displayLocation: String?,
    val provider: String?,
    val remote: Boolean,
)

/**
 * Unified device-file engine backing [AndroidDeviceFiles].
 * Uses stable `/folders/...` identifiers exclusively, validates live permissions on every call,
 * never falls back between SAF and Shell, restricts Download to top-level regular files,
 * and coordinates cross-directory searches with shared budgets and deduplication.
 */
internal class DeviceFilesEngine(
    private val store: DeviceDirectoryStore,
    private val safRoots: (() -> List<SafRoot>)?,
    private val safList: ((path: String, cursor: String?, limit: Int) -> FolderPage)?,
    private val safSearch: (suspend (DeviceFileSearchQuery) -> DeviceFileSearchResult)?,
    private val safImport: (suspend (path: String, workspace: String) -> DeviceFileImport)?,
    private val helperConnected: () -> Boolean,
    private val downloadList: (cursor: String?, limit: Int) -> DeviceFilePage,
    private val downloadSearch: (DeviceFileSearchQuery) -> DeviceFileSearchResult,
    private val downloadImport: suspend (path: String, workspace: String) -> DeviceFileImport,
    private val nowMs: () -> Long = System::currentTimeMillis,
) : DeviceFilesPort {

    override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage {
        val clean = path?.trimEnd('/')?.takeUnless { it.isEmpty() || it == "/folders" }
        if (clean == null) return listRoots()
        val parts = FolderFiles.parts(clean)
        if (parts.first() == DOWNLOAD_SEGMENT) {
            requireDownloadAllowed()
            if (parts.size > 1) {
                throw fail("not_a_directory", "Download access only includes top-level files, not subfolders.")
            }
            requireHelperConnected()
            val page = downloadList(cursor, limit.coerceIn(1, FolderFiles.MAX_LIST_LIMIT))
            val filesOnly = page.entries.filter { !it.isDirectory }
            return page.copy(entries = filesOnly, truncated = page.truncated || page.nextCursor != null)
        }
        val listFn = safList ?: throw fail("folder_access_denied", "System folder access is unavailable on this device.")
        val page = listFn(clean, cursor, limit.coerceIn(1, FolderFiles.MAX_LIST_LIMIT))
        val entries = page.entries.map { e ->
            DeviceFileEntry(
                name = e.name,
                path = e.path,
                isDirectory = e.directory,
                size = if (e.directory) null else e.size,
                modifiedAt = e.modifiedAt,
                writable = e.writable,
            )
        }
        return DeviceFilePage(entries, page.nextCursor, page.truncated || page.nextCursor != null, page.reason)
    }

    private fun listRoots(): DeviceFilePage {
        val descriptions = store.descriptions()
        val available = mutableListOf<DeviceFileEntry>()
        val unavailable = mutableListOf<DeviceDirectoryIssue>()

        safRoots?.invoke().orEmpty().forEach { root ->
            if (root.available) {
                available += DeviceFileEntry(
                    name = root.name,
                    path = root.path,
                    isDirectory = true,
                    description = descriptions[root.path]?.takeIf { it.isNotBlank() },
                    displayLocation = root.displayLocation,
                    provider = root.provider,
                    readable = true,
                    writable = root.canCreate,
                    recursive = true,
                    remote = root.remote,
                )
            } else {
                unavailable += DeviceDirectoryIssue(
                    path = root.path,
                    reason = "folder_access_denied",
                    name = root.name,
                    displayLocation = root.displayLocation,
                    provider = root.provider,
                )
            }
        }

        if (store.downloadTopLevelEnabled()) {
            val physical = store.downloadPhysicalPath()
            if (helperConnected()) {
                available += DeviceFileEntry(
                    name = DOWNLOAD_NAME,
                    path = FolderFiles.DOWNLOAD_PATH,
                    isDirectory = true,
                    description = descriptions[FolderFiles.DOWNLOAD_PATH]?.takeIf { it.isNotBlank() },
                    displayLocation = physical,
                    readable = true,
                    writable = false,
                    recursive = false,
                    remote = false,
                )
            } else {
                unavailable += DeviceDirectoryIssue(
                    path = FolderFiles.DOWNLOAD_PATH,
                    reason = "helper_unavailable",
                    name = DOWNLOAD_NAME,
                    displayLocation = physical,
                )
            }
        }

        return DeviceFilePage(entries = available, unavailable = unavailable)
    }

    override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult {
        validateSearchQuery(query)
        val rawTargets = query.paths.map { it.trimEnd('/') }.filter { it.isNotEmpty() }.distinct()
        val isGlobal = rawTargets.isEmpty() || rawTargets == listOf("/folders")
        val liveSaf = safRoots?.invoke().orEmpty()
        val safByPath = liveSaf.associateBy { it.path }

        val targets = mutableListOf<String>()
        val skipped = mutableListOf<DeviceDirectoryIssue>()
        val failed = mutableListOf<DeviceDirectoryIssue>()

        if (isGlobal) {
            for (root in liveSaf) {
                when {
                    !root.available -> failed += DeviceDirectoryIssue(root.path, "folder_access_denied", root.name, root.displayLocation, root.provider)
                    root.remote -> skipped += DeviceDirectoryIssue(root.path, "remote_provider", root.name, root.displayLocation, root.provider)
                    else -> targets += root.path
                }
            }
            if (store.downloadTopLevelEnabled()) {
                if (helperConnected()) {
                    targets += FolderFiles.DOWNLOAD_PATH
                } else {
                    failed += DeviceDirectoryIssue(FolderFiles.DOWNLOAD_PATH, "helper_unavailable", DOWNLOAD_NAME, store.downloadPhysicalPath())
                }
            }
        } else {
            for (target in rawTargets) {
                FolderFiles.parts(target)
                targets += target
            }
        }

        val soleExplicit = !isGlobal && targets.size == 1
        val deadline = nowMs() + query.timeoutMs
        val searched = mutableListOf<String>()
        val entries = mutableListOf<DeviceFileEntry>()
        val seenKeys = HashSet<String>()
        var visited = 0
        var truncated = false
        var reason: String? = null

        fun dedupKey(entryPath: String): String {
            val parts = try { FolderFiles.parts(entryPath) } catch (_: SandboxError) { return entryPath }
            val rootPath = "/folders/${parts.first()}"
            val baseLocation = when {
                rootPath == FolderFiles.DOWNLOAD_PATH -> store.downloadPhysicalPath()
                else -> safByPath[rootPath]?.displayLocation
            }
            if (baseLocation == null) return entryPath
            val rel = parts.drop(1).joinToString("/")
            return if (rel.isEmpty()) baseLocation else "$baseLocation/$rel"
        }

        fun issueFor(target: String, code: String): DeviceDirectoryIssue {
            val rootId = runCatching { "/folders/${FolderFiles.parts(target).first()}" }.getOrNull()
            if (rootId == FolderFiles.DOWNLOAD_PATH) {
                return DeviceDirectoryIssue(target, code, DOWNLOAD_NAME, store.downloadPhysicalPath())
            }
            val root = rootId?.let { safByPath[it] }
            return DeviceDirectoryIssue(target, code, root?.name, root?.displayLocation, root?.provider)
        }

        for ((index, target) in targets.withIndex()) {
            val remainingMs = (deadline - nowMs()).toInt()
            val remainingEntries = query.maxEntries - visited
            val remainingResults = query.maxResults - entries.size
            val exhaustedReason = when {
                remainingMs <= 0 -> "timeout"
                remainingEntries <= 0 -> "max_entries"
                remainingResults <= 0 -> "max_results"
                else -> null
            }
            if (exhaustedReason != null) {
                truncated = true
                if (reason == null) reason = exhaustedReason
                for (rest in targets.subList(index, targets.size)) {
                    skipped += issueFor(rest, exhaustedReason)
                }
                break
            }

            val subQuery = query.copy(
                paths = listOf(target),
                maxEntries = remainingEntries,
                maxResults = remainingResults,
                timeoutMs = remainingMs.coerceAtLeast(1),
            )

            val subResult = try {
                executeSingleSearch(target, subQuery)
            } catch (e: SandboxError) {
                if (soleExplicit) throw e
                failed += issueFor(target, e.code)
                continue
            } catch (_: SecurityException) {
                if (soleExplicit) throw fail("device_access_denied", "Device file access was denied.")
                failed += issueFor(target, "device_access_denied")
                continue
            } catch (_: IOException) {
                if (soleExplicit) throw fail("device_file_io", "Could not search the directory.")
                failed += issueFor(target, "device_file_io")
                continue
            }

            searched += target
            visited += subResult.visited
            for (entry in subResult.entries) {
                if (!seenKeys.add(dedupKey(entry.path))) continue
                if (entries.size >= query.maxResults) {
                    truncated = true
                    if (reason == null) reason = "max_results"
                    break
                }
                entries += entry
            }
            if (subResult.truncated) {
                truncated = true
                if (reason == null) reason = subResult.reason
                val budgetStop = subResult.reason in GLOBAL_BUDGET_REASONS &&
                    (subResult.reason != "max_results" || entries.size >= query.maxResults)
                if (budgetStop && index + 1 < targets.size) {
                    val stopReason = subResult.reason!!
                    for (rest in targets.subList(index + 1, targets.size)) {
                        skipped += issueFor(rest, stopReason)
                    }
                    break
                }
            }
        }

        return DeviceFileSearchResult(
            entries = entries,
            visited = visited,
            truncated = truncated,
            reason = reason,
            searched = searched,
            skipped = skipped,
            failed = failed,
        )
    }

    private suspend fun executeSingleSearch(target: String, subQuery: DeviceFileSearchQuery): DeviceFileSearchResult {
        val parts = FolderFiles.parts(target)
        if (parts.first() == DOWNLOAD_SEGMENT) {
            requireDownloadAllowed()
            if (parts.size > 1) {
                throw fail("not_a_directory", "Download access only includes top-level files, not subfolders.")
            }
            requireHelperConnected()
            val result = downloadSearch(subQuery.copy(maxDepth = 0, includeDirectories = false))
            val filesOnly = result.entries.filter { !it.isDirectory && FolderFiles.parts(it.path).size == 2 }
            return result.copy(entries = filesOnly, searched = listOf(target))
        }
        val searchFn = safSearch ?: throw fail("folder_access_denied", "System folder access is unavailable on this device.")
        return searchFn(subQuery)
    }

    override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
        val parts = FolderFiles.parts(path)
        if (parts.first() == DOWNLOAD_SEGMENT) {
            requireDownloadAllowed()
            if (parts.size != 2) {
                throw fail("not_a_file", "Download access only includes top-level files, not subfolders.")
            }
            requireHelperConnected()
            return downloadImport(path, workspace)
        }
        val importFn = safImport ?: throw fail("folder_access_denied", "System folder access is unavailable on this device.")
        return importFn(path, workspace)
    }

    override suspend fun updateDirectoryDescription(path: String, description: String): DeviceFileEntry {
        val clean = path.trim().trimEnd('/')
        val parts = FolderFiles.parts(clean)
        if (parts.size != 1) {
            throw fail("invalid_folder_path", "Pass a root /folders identifier returned by list_device_files.")
        }
        if (clean == FolderFiles.DOWNLOAD_PATH) {
            if (!store.downloadTopLevelEnabled()) {
                throw fail("not_found", "Download folder is not enabled.")
            }
            val saved = saveDescription(clean, description)
            return DeviceFileEntry(
                name = DOWNLOAD_NAME,
                path = clean,
                isDirectory = true,
                description = saved.takeIf { it.isNotBlank() },
                displayLocation = store.downloadPhysicalPath(),
                readable = helperConnected(),
                writable = false,
                recursive = false,
                remote = false,
            )
        }
        val root = safRoots?.invoke()?.firstOrNull { it.path == clean }
            ?: throw fail("not_found", "Directory not found.")
        val saved = saveDescription(clean, description)
        return DeviceFileEntry(
            name = root.name,
            path = root.path,
            isDirectory = true,
            description = saved.takeIf { it.isNotBlank() },
            displayLocation = root.displayLocation,
            provider = root.provider,
            readable = root.available,
            writable = root.canCreate,
            recursive = true,
            remote = root.remote,
        )
    }

    private fun saveDescription(path: String, description: String): String = try {
        store.setDescription(path, description)
    } catch (_: IllegalArgumentException) {
        throw fail("invalid", "Invalid directory description.")
    }

    private fun validateSearchQuery(query: DeviceFileSearchQuery) {
        val after = query.modifiedAfter
        val before = query.modifiedBefore
        if (query.maxDepth !in 0..10 || query.maxEntries !in 1..5000 || query.timeoutMs !in 1..5000 ||
            query.maxResults !in 1..100 ||
            (after != null && after < 0) || (before != null && before < 0) ||
            (after != null && before != null && after > before)) {
            throw fail("invalid", "Invalid search limits or modification time range.")
        }
    }

    private fun requireDownloadAllowed() {
        if (!store.downloadTopLevelEnabled()) {
            throw fail("device_access_denied", "Download folder access is turned off in Mika settings.")
        }
    }

    private fun requireHelperConnected() {
        if (!helperConnected()) {
            throw fail("helper_unavailable", "Download folder is unavailable while the phone helper is disconnected.")
        }
    }

    private fun fail(code: String, message: String) = SandboxError(code, message, recoverable = true)

    companion object {
        internal const val DOWNLOAD_NAME = "Download"
        private const val DOWNLOAD_SEGMENT = "download"
        private val GLOBAL_BUDGET_REASONS = setOf("timeout", "max_entries", "max_results")
    }
}

/**
 * Android implementation of [DeviceFilesPort].
 * Exposes SAF grants and optional Download top-level access behind unified `/folders/...` identifiers.
 */
internal class AndroidDeviceFiles(
    private val hub: HelperHub,
    private val directoryStore: DeviceDirectoryStore,
    private val copies: DeviceWorkspaceImports,
    private val folders: GrantedFolderFiles? = null,
) : DeviceFilesPort {
    constructor(
        hub: HelperHub,
        dirs: SandboxDirs,
        sandbox: AndroidSandbox,
        directoryStore: DeviceDirectoryStore,
        imports: DeviceImportStore,
        resolveWorkspace: (String) -> WorkspaceKey = WorkspaceKey::parse,
        conversationIdFor: (String) -> String = { it },
        limits: () -> AttachmentLimits = { AttachmentLimits.DEFAULT },
        folders: GrantedFolderFiles? = null,
    ) : this(
        hub,
        directoryStore,
        DeviceWorkspaceImports(dirs, sandbox::freeBytes, imports, resolveWorkspace, conversationIdFor, limits),
        folders,
    )

    private val engine = DeviceFilesEngine(
        store = directoryStore,
        safRoots = folders?.let { f ->
            {
                f.grants().map { g ->
                    SafRoot(g.path, g.name, g.available, g.canCreate, g.displayLocation, g.provider, g.remote)
                }
            }
        },
        safList = folders?.let { f -> { p, c, l -> f.list(p, c, l) } },
        safSearch = folders?.let { f -> { q -> f.search(q) } },
        safImport = folders?.let { f -> { p, ws -> copies.fromFolder(p, ws) { f.openForImport(it) } } },
        helperConnected = { hub.shell.value != null },
        downloadList = ::listDownload,
        downloadSearch = ::searchDownload,
        downloadImport = ::importDownload,
    )

    override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage =
        withContext(Dispatchers.IO) { engine.list(path, cursor, limit) }

    override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult =
        withContext(Dispatchers.IO) { engine.search(query) }

    override suspend fun importFile(path: String, workspace: String): DeviceFileImport =
        withContext(Dispatchers.IO) { engine.importFile(path, workspace) }

    override suspend fun updateDirectoryDescription(path: String, description: String): DeviceFileEntry =
        withContext(Dispatchers.IO) { engine.updateDirectoryDescription(path, description) }

    private fun listDownload(cursor: String?, limit: Int): DeviceFilePage {
        val response = callHelper { hub.listFiles(directoryStore.downloadPhysicalPath(), cursor, limit) }
        requireOk(response)
        val names = response.getStringArrayList("names") ?: arrayListOf()
        val types = response.getIntArray("types") ?: intArrayOf()
        val sizes = response.getLongArray("sizes")?.takeIf { it.size == names.size }
        val modified = response.getLongArray("modified")?.takeIf { it.size == names.size }
        if (names.size != types.size) throw failure("helper_error", "Invalid directory response from phone helper.")
        val entries = names.mapIndexedNotNull { index, name ->
            if (types[index] != 1) return@mapIndexedNotNull null
            DeviceFileEntry(
                name = name,
                path = "${FolderFiles.DOWNLOAD_PATH}/$name",
                isDirectory = false,
                size = sizes?.get(index)?.takeIf { it >= 0 },
                modifiedAt = modified?.get(index)?.takeIf { it >= 0 },
            )
        }
        val next = response.getString("next")
        return DeviceFilePage(entries, next, truncated = next != null)
    }

    private fun searchDownload(query: DeviceFileSearchQuery): DeviceFileSearchResult {
        val physicalRoot = directoryStore.downloadPhysicalPath()
        val response = callHelper {
            hub.searchFiles(
                physicalRoot,
                query.name,
                query.extension,
                query.modifiedAfter ?: -1,
                query.modifiedBefore ?: -1,
                0,
                query.maxEntries,
                query.timeoutMs,
            )
        }
        requireOk(response)
        val paths = response.getStringArrayList("paths") ?: throw failure("helper_error", "Invalid search response from phone helper.")
        val types = response.getIntArray("types")?.takeIf { it.size == paths.size }
        val sizes = response.getLongArray("sizes")?.takeIf { it.size == paths.size }
        val modified = response.getLongArray("modified")?.takeIf { it.size == paths.size }
        val canonicalRoot = runCatching { File(physicalRoot).canonicalPath }.getOrDefault(physicalRoot)
        val entries = mutableListOf<DeviceFileEntry>()
        var hitMaxResults = false
        for ((index, rawPath) in paths.withIndex()) {
            if (types?.get(index) == 2) continue
            val file = File(rawPath)
            if (file.parent != physicalRoot && file.parent != canonicalRoot) continue
            if (entries.size >= query.maxResults) {
                hitMaxResults = true
                break
            }
            entries += DeviceFileEntry(
                name = file.name,
                path = "${FolderFiles.DOWNLOAD_PATH}/${file.name}",
                isDirectory = false,
                size = sizes?.get(index)?.takeIf { it >= 0 },
                modifiedAt = modified?.get(index)?.takeIf { it >= 0 },
            )
        }
        val truncated = response.getBoolean("truncated") || hitMaxResults
        val reason = response.getString("reason") ?: if (hitMaxResults) "max_results" else null
        return DeviceFileSearchResult(entries, response.getInt("visited"), truncated, reason, searched = listOf(FolderFiles.DOWNLOAD_PATH))
    }

    private suspend fun importDownload(path: String, workspace: String): DeviceFileImport {
        val name = FolderFiles.parts(path)[1]
        val physicalFile = "${directoryStore.downloadPhysicalPath()}/$name"
        return copies.fromHelper(path, workspace) {
            val response = callHelper { hub.openFile(physicalFile) }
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
    } catch (_: Exception) {
        throw failure("helper_unavailable", "Phone helper is unavailable. Reconnect it and try again.")
    }

    private fun failure(code: String, message: String) = SandboxError(code, message, recoverable = true)
}
