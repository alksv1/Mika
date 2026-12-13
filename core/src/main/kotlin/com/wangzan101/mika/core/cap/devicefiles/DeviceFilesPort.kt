package com.wangzan101.mika.core.cap.devicefiles

import com.wangzan101.mika.core.workspace.DeviceDirectoryIssue
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileImport
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError

data class DeviceFilePage(
    val entries: List<DeviceFileEntry>,
    val nextCursor: String? = null,
    val truncated: Boolean = false,
    val reason: String? = null,
    val unavailable: List<DeviceDirectoryIssue> = emptyList(),
)

/**
 * Platform access to user-authorized device folders using stable `/folders/...` identifiers.
 * Null path (or `/folders`) lists available roots with metadata and any currently unavailable roots.
 * Check live platform permissions on every call; never expose app-private files or fall back across sources.
 * List pages must be stable and contain at most [limit] entries.
 * Import only regular files into the named conversation's workspace, under its tree lock,
 * with size and storage limits and no overwrite. Remove partial files on failure or cancellation.
 * Return the actual /workspace path and size; throw SandboxError with a safe message on expected errors.
 */
interface DeviceFilesPort {
    suspend fun list(path: String?, cursor: String?, limit: Int): DeviceFilePage
    suspend fun importFile(path: String, workspace: String): DeviceFileImport
    suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult
    suspend fun updateDirectoryDescription(path: String, description: String): DeviceFileEntry =
        throw SandboxError("unsupported", "Directory descriptions are unavailable.", true)
}
