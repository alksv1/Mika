package com.wangzan101.mika.task

import android.os.Bundle
import android.os.ParcelFileDescriptor
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.AndroidSandbox
import com.wangzan101.mika.cap.sandbox.AttachmentLimits
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.cap.sandbox.SandboxDirs
import com.wangzan101.mika.cap.sandbox.WorkspaceKey
import com.wangzan101.mika.core.cap.devicefiles.DeviceDirectoryHint
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilePage
import com.wangzan101.mika.core.cap.devicefiles.DeviceFilesPort
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.files.DevicePathOperation
import com.wangzan101.mika.files.ResolvedDevicePath
import com.wangzan101.mika.files.UnifiedDeviceDirectory
import com.wangzan101.mika.files.discoverDeviceDirectories
import com.wangzan101.mika.files.findDeviceDirectory
import com.wangzan101.mika.files.isDeviceRootListPath
import com.wangzan101.mika.files.resolveDevicePath
import com.wangzan101.mika.files.resolveShellChildPath
import com.wangzan101.mika.files.toSnapshot
import com.wangzan101.mika.settings.DeviceDirectory
import com.wangzan101.mika.settings.DeviceDirectoryStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Read device files and copy them into the conversation workspace. Discovered directories share
 * stable `/folders/...` identifiers with SAF preferred over Shell, and every access re-verifies
 * live grants without downgrading on failure.
 */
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

    private fun liveGrants() = folders?.grants().orEmpty().map { it.toSnapshot() }

    private fun shellStatus(directory: DeviceDirectory): String =
        if (hub.shell.value == null) "helper_unavailable"
        else try { hub.listFiles(directory.path, null, 1).getString("status") ?: "helper_error" }
        catch (_: Exception) { "helper_unavailable" }

    private fun discover(): List<UnifiedDeviceDirectory> =
        discoverDeviceDirectories(liveGrants(), directoryStore.directories(), directoryStore::canonical, ::shellStatus)

    private fun hint(directory: UnifiedDeviceDirectory) = DeviceDirectoryHint(
        path = directory.id,
        name = directory.name,
        description = directory.description,
        source = directory.descriptionSource,
        status = directory.status,
        displayLocation = directory.displayLocation,
        writable = directory.writable,
        recursive = directory.recursive,
        provider = directory.providerAuthority.takeIf { directory.displayLocation == null },
    )

    override suspend fun listDirectoryHints(): List<DeviceDirectoryHint> = withContext(Dispatchers.IO) {
        discover().map(::hint)
    }

    override suspend fun updateDirectoryDescription(path: String, description: String): DeviceDirectoryHint = withContext(Dispatchers.IO) {
        val directory = findDeviceDirectory(path, discover())
            ?: throw failure("not_found", "Directory hint not found.")
        if (directory.savedPaths.isEmpty()) {
            throw failure("unsupported", "Updating description for this directory is not supported yet.")
        }
        var updated: DeviceDirectory? = null
        for (savedPath in directory.savedPaths) {
            updated = try { directoryStore.updateDescription(savedPath, description) }
            catch (_: NoSuchElementException) { continue }
            catch (_: IllegalArgumentException) { throw failure("invalid", "Invalid directory description.") }
        }
        val saved = updated ?: throw failure("not_found", "Directory hint not found.")
        hint(directory.copy(description = saved.description, descriptionSource = saved.source))
    }

    override suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage = withContext(Dispatchers.IO) {
        if (isDeviceRootListPath(path)) {
            return@withContext DeviceFilePage(discover().filter { it.readable }.map { dir ->
                DeviceFileEntry(
                    name = dir.name,
                    path = dir.id,
                    isDirectory = true,
                    displayLocation = dir.displayLocation,
                    description = dir.description.takeIf { it.isNotBlank() },
                    writable = dir.writable,
                    provider = dir.providerAuthority.takeIf { dir.displayLocation == null },
                )
            })
        }
        val requested = path!!
        val grants = liveGrants()
        val saved = directoryStore.directories()
        val authorized = directoryStore.authorizationSnapshot().directories
        when (val resolved = resolveDevicePath(requested, DevicePathOperation.List, grants, authorized, saved, directoryStore::canonical)) {
            is ResolvedDevicePath.Denied -> throw failure(resolved.code, resolved.message)
            is ResolvedDevicePath.Saf -> {
                val saf = folders ?: throw failure("folder_access_denied", "Folder access is unavailable.")
                val page = saf.list(resolved.folderPath, cursor, limit.coerceIn(1, 128))
                return@withContext DeviceFilePage(
                    entries = page.entries.map {
                        DeviceFileEntry(it.name, it.path, it.directory, if (it.directory) null else it.size, writable = it.writable)
                    },
                    nextCursor = page.nextCursor,
                    truncated = page.truncated,
                )
            }
            is ResolvedDevicePath.Shell -> {
                val response = callHelper { hub.listFiles(resolved.physicalPath, cursor, limit.coerceIn(1, 128)) }
                requireOk(response)
                val names = response.getStringArrayList("names") ?: arrayListOf()
                val types = response.getIntArray("types") ?: intArrayOf()
                val sizes = response.getLongArray("sizes")?.takeIf { it.size == names.size }
                val modified = response.getLongArray("modified")?.takeIf { it.size == names.size }
                if (names.size != types.size) throw failure("helper_error", "Invalid directory response from phone helper.")
                val canonicalBase = directoryStore.canonical(resolved.physicalPath)
                val entries = names.mapIndexedNotNull { index, name ->
                    when (types[index]) {
                        1, 2 -> {
                            val mappedPath = resolveShellChildPath(
                                rawPhysicalPath = "$canonicalBase/$name",
                                canonicalBase = canonicalBase,
                                responseBase = requested,
                                shellRootCanonical = resolved.rootPath,
                                grants = grants,
                                saved = saved,
                                canonical = directoryStore::canonical,
                                omitDenied = false,
                            )!!
                            DeviceFileEntry(name, mappedPath, types[index] == 2,
                                sizes?.get(index)?.takeIf { it >= 0 && types[index] == 1 },
                                modified?.get(index)?.takeIf { it >= 0 })
                        }
                        else -> null
                    }
                }
                DeviceFilePage(entries, response.getString("next"))
            }
        }
    }

    override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult = withContext(Dispatchers.IO) {
        val grants = liveGrants()
        val saved = directoryStore.directories()
        val authorized = directoryStore.authorizationSnapshot().directories
        when (val resolved = resolveDevicePath(query.path, DevicePathOperation.Search, grants, authorized, saved, directoryStore::canonical)) {
            is ResolvedDevicePath.Denied -> throw failure(resolved.code, resolved.message)
            is ResolvedDevicePath.Saf -> {
                val saf = folders ?: throw failure("folder_access_denied", "Folder access is unavailable.")
                return@withContext saf.search(query.copy(path = resolved.folderPath))
            }
            is ResolvedDevicePath.Shell -> {
                val response = callHelper { hub.searchFiles(resolved.physicalPath, query.name, query.extension, query.modifiedAfter ?: -1, query.modifiedBefore ?: -1, query.maxDepth, query.maxEntries, query.timeoutMs) }
                requireOk(response)
                val paths = response.getStringArrayList("paths") ?: throw failure("helper_error", "Invalid search response from phone helper.")
                val types = response.getIntArray("types")?.takeIf { it.size == paths.size }
                val sizes = response.getLongArray("sizes")?.takeIf { it.size == paths.size }
                val modified = response.getLongArray("modified")?.takeIf { it.size == paths.size }
                val canonicalBase = directoryStore.canonical(resolved.physicalPath)
                val entries = paths.mapIndexedNotNull { index, rawPath ->
                    val isDirectory = types?.get(index) == 2
                    if (isDirectory && !query.includeDirectories) return@mapIndexedNotNull null
                    val mappedPath = resolveShellChildPath(
                        rawPhysicalPath = rawPath,
                        canonicalBase = canonicalBase,
                        responseBase = query.path,
                        shellRootCanonical = resolved.rootPath,
                        grants = grants,
                        saved = saved,
                        canonical = directoryStore::canonical,
                        omitDenied = true,
                    ) ?: return@mapIndexedNotNull null
                    DeviceFileEntry(
                        name = File(rawPath).name,
                        path = mappedPath,
                        isDirectory = isDirectory,
                        size = sizes?.get(index)?.takeIf { it >= 0 && !isDirectory },
                        modifiedAt = modified?.get(index)?.takeIf { it >= 0 },
                    )
                }
                DeviceFileSearchResult(entries, response.getInt("visited"), response.getBoolean("truncated"), response.getString("reason"))
            }
        }
    }

    override suspend fun importFile(path: String, workspace: String): DeviceFileImport {
        val resolved = withContext(Dispatchers.IO) {
            resolveDevicePath(path, DevicePathOperation.Import, liveGrants(),
                directoryStore.authorizationSnapshot().directories, directoryStore.directories(), directoryStore::canonical)
        }
        when (resolved) {
            is ResolvedDevicePath.Denied -> throw failure(resolved.code, resolved.message)
            is ResolvedDevicePath.Saf -> {
                val saf = folders ?: throw failure("folder_access_denied", "Folder access is unavailable.")
                return copies.fromFolder(path, workspace) { saf.openForImport(resolved.folderPath) }
            }
            is ResolvedDevicePath.Shell -> {
                return copies.fromHelper(path, workspace) {
                    val response = callHelper { hub.openFile(resolved.physicalPath) }
                    requireOk(response)
                    @Suppress("DEPRECATION")
                    response.getParcelable<ParcelFileDescriptor>("fd")
                        ?: throw failure("helper_error", "Phone helper did not return a file.")
                }
            }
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
