package com.wangzan101.mika.cap.sandbox

import android.content.Context
import android.content.Intent
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Environment
import android.os.OperationCanceledException
import android.os.SystemClock
import android.os.storage.StorageManager
import android.provider.DocumentsContract as Docs
import com.wangzan101.mika.core.cap.sandbox.FolderEntry
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderPage
import com.wangzan101.mika.core.workspace.DeviceFileEntry
import com.wangzan101.mika.core.workspace.DeviceFileSearchQuery
import com.wangzan101.mika.core.workspace.DeviceFileSearchResult
import com.wangzan101.mika.core.workspace.SandboxError
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

/** True when [authority] belongs to Android's built-in local storage or local downloads providers. */
internal fun isLocalSafAuthority(authority: String?): Boolean =
    authority == "com.android.externalstorage.documents" ||
        authority == "com.android.providers.downloads.documents"

/** A display label from a known system provider. File operations always use the SAF grant. */
internal fun grantedFolderLocation(authority: String?, documentId: String, volumeRoot: (String) -> String?): String? {
    val location = when (authority) {
        "com.android.externalstorage.documents" -> {
            val split = documentId.indexOf(':')
            if (split < 1) return null
            val root = volumeRoot(documentId.substring(0, split)) ?: return null
            val relative = documentId.substring(split + 1)
            if (relative.isEmpty()) root else "$root/$relative"
        }
        "com.android.providers.downloads.documents" -> {
            if (!documentId.startsWith("raw:/")) return null
            documentId.removePrefix("raw:")
        }
        else -> return null
    }
    if (!location.startsWith('/') || location.any { it.isISOControl() || it == '\\' }) return null
    return location.takeUnless { it.drop(1).split('/').any { part -> part.isEmpty() || part == "." || part == ".." } }
}

/** Readable provider/volume hint when a grant is remote or has no resolvable local path. */
internal fun grantedFolderProvider(authority: String?, documentId: String, appLabel: String? = null): String? {
    if (authority == "com.android.externalstorage.documents") {
        val split = documentId.indexOf(':')
        if (split > 0) {
            val volume = documentId.substring(0, split)
            val rel = documentId.substring(split + 1)
            return if (rel.isEmpty()) volume else "$volume/$rel"
        }
    }
    return appLabel?.trim()?.takeIf { it.isNotEmpty() } ?: authority?.trim()?.takeIf { it.isNotEmpty() }
}

/** Pure SAF child row used for deterministic bounded cursor pagination and JVM testing. */
internal data class SafChildItem(
    val name: String,
    val directory: Boolean,
    val writable: Boolean,
    val size: Long?,
    val modifiedAt: Long?,
)

/**
 * Bounded lexicographical cursor pagination over SAF directory children.
 * Handles unsorted providers, excludes ambiguous duplicate display names and invalid names,
 * and reports truncation when the provider is still loading or exceeds [scanLimit].
 */
internal fun paginateSafChildren(
    parentPath: String,
    items: Sequence<SafChildItem>,
    cursor: String?,
    limit: Int,
    providerLoading: Boolean = false,
    scanLimit: Int = 10_000,
): FolderPage {
    if (limit !in 1..FolderFiles.MAX_LIST_LIMIT) {
        throw SandboxError("invalid", "Limit must be between 1 and ${FolderFiles.MAX_LIST_LIMIT}.", true)
    }
    if (cursor != null && (cursor.length > 4096 || '/' in cursor || '\u0000' in cursor)) {
        throw SandboxError("invalid", "Invalid pagination cursor.", true)
    }
    val base = parentPath.trimEnd('/')
    val candidates = HashMap<String, SafChildItem>()
    val duplicates = HashSet<String>()
    var scanned = 0
    var scanLimitHit = false
    var skippedAmbiguous = false
    var skippedInvalid = false

    for (item in items) {
        if (++scanned > scanLimit) {
            scanLimitHit = true
            break
        }
        if (cursor != null && item.name <= cursor) continue
        if (!validSafChildPath(base, item.name)) {
            skippedInvalid = true
            continue
        }
        if (item.name in duplicates) {
            skippedAmbiguous = true
            continue
        }
        if (item.name in candidates) {
            candidates.remove(item.name)
            duplicates.add(item.name)
            skippedAmbiguous = true
            continue
        }
        candidates[item.name] = item
    }

    val ordered = candidates.values.sortedBy { it.name }
    val pageItems = ordered.take(limit)
    val hasMore = ordered.size > limit
    val entries = pageItems.map { item ->
        FolderEntry(
            path = "$base/${item.name}",
            name = item.name,
            directory = item.directory,
            writable = item.writable,
            size = if (item.directory) null else item.size,
            modifiedAt = item.modifiedAt,
        )
    }
    val nextCursor = if (hasMore) entries.last().name else null
    val reason = when {
        scanLimitHit -> "scan_limit"
        providerLoading -> "provider_loading"
        skippedAmbiguous -> "ambiguous_file"
        skippedInvalid -> "invalid_entry_name"
        else -> null
    }
    val truncated = hasMore || reason != null
    return FolderPage(entries, nextCursor, truncated, reason)
}

internal fun validSafChildPath(parent: String, name: String): Boolean {
    if ('/' in name) return false
    return try {
        FolderFiles.parts("$parent/$name")
        true
    } catch (_: SandboxError) {
        false
    }
}

/** SAF grants are the authority. Display locations are never used for access. */
class GrantedFolderFiles(private val context: Context) : FolderFiles {
    private val resolver get() = context.contentResolver

    data class Grant(
        val uri: Uri,
        val path: String,
        val name: String,
        val writable: Boolean,
        val available: Boolean,
        val canCreate: Boolean,
        val displayLocation: String?,
        val provider: String?,
        val remote: Boolean,
    )

    private data class Doc(val id: String, val name: String, val mime: String, val flags: Int, val size: Long?, val modified: Long?) {
        val directory get() = mime == Docs.Document.MIME_TYPE_DIR
        val writable get() = flags and (if (directory) Docs.Document.FLAG_DIR_SUPPORTS_CREATE else Docs.Document.FLAG_SUPPORTS_WRITE) != 0
    }

    fun grants(): List<Grant> = synchronized(lock) {
        permissions().map { permission ->
            val uri = permission.uri
            val treeDocId = runCatching { Docs.getTreeDocumentId(uri) }.getOrNull().orEmpty()
            val doc = try { metadata(document(uri, treeDocId)) } catch (_: Exception) { null }
            val available = doc?.directory == true
            val remote = !isLocalSafAuthority(uri.authority)
            val location = doc?.takeIf { it.directory }?.let { grantedFolderLocation(uri.authority, it.id, ::volumeRoot) }
            val provider = if (remote || location == null) {
                grantedFolderProvider(uri.authority, doc?.id ?: treeDocId, providerAppLabel(uri.authority))
            } else {
                null
            }
            Grant(
                uri = uri,
                path = rootPath(uri),
                name = doc?.name ?: uri.lastPathSegment.orEmpty(),
                writable = permission.isWritePermission,
                available = available,
                canCreate = available && permission.isWritePermission && doc?.writable == true,
                displayLocation = location,
                provider = provider,
                remote = remote,
            )
        }
    }

    private fun providerAppLabel(authority: String?): String? {
        if (authority.isNullOrBlank()) return null
        return runCatching {
            val pm = context.packageManager
            pm.resolveContentProvider(authority, 0)?.loadLabel(pm)?.toString()
        }.getOrNull()
    }

    private fun volumeRoot(id: String): String? {
        if (id == "primary") return Environment.getExternalStorageDirectory().absolutePath
        if (Build.VERSION.SDK_INT < 30) return null
        return try {
            context.getSystemService(StorageManager::class.java)?.storageVolumes
                ?.firstOrNull { it.uuid?.equals(id, ignoreCase = true) == true }?.directory?.absolutePath
        } catch (_: SecurityException) { null }
    }

    fun authorize(uri: Uri, flags: Int) = guarded {
        if (!Docs.isTreeUri(uri)) fail("invalid_folder", "Choose a folder using the system picker.")
        val modes = flags and accessFlags
        if (modes and Intent.FLAG_GRANT_READ_URI_PERMISSION == 0) fail("folder_access_denied", "The provider did not grant read access.")
        if (!metadata(document(uri, Docs.getTreeDocumentId(uri))).directory) fail("invalid_folder", "Choose a folder.")
        resolver.takePersistableUriPermission(uri, modes)
        // Taking a narrower grant does not remove a previously persisted write permission.
        if (modes and Intent.FLAG_GRANT_WRITE_URI_PERMISSION == 0 && permissions().any { it.uri == uri && it.isWritePermission })
            resolver.releasePersistableUriPermission(uri, Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
    }

    fun revoke(uri: Uri) = synchronized(lock) {
        val permission = permissions().firstOrNull { it.uri == uri } ?: return@synchronized
        val flags = (if (permission.isReadPermission) Intent.FLAG_GRANT_READ_URI_PERMISSION else 0) or
            (if (permission.isWritePermission) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
        resolver.releasePersistableUriPermission(uri, flags)
    }

    override fun list(path: String?, cursor: String?, limit: Int): FolderPage = guarded {
        if (path == null || path == "/folders") {
            return@guarded FolderPage(grants().filter { it.available }.map {
                FolderEntry(
                    path = it.path,
                    name = it.name,
                    directory = true,
                    writable = it.canCreate,
                    displayLocation = it.displayLocation,
                    provider = it.provider,
                    remote = it.remote,
                )
            })
        }
        val (tree, parts) = resolveGrant(path)
        val parent = descend(tree, parts)
        if (!parent.directory) fail("not_a_directory", "The selected path is not a folder.")
        val canWrite = permissions().any { it.uri == tree && it.isWritePermission }
        val uri = Docs.buildChildDocumentsUriUsingTree(tree, parent.id)
        resolver.query(uri, columns, null, null, null)?.use { c ->
            val loading = c.extras.getBoolean(Docs.EXTRA_LOADING)
            val rows = sequence {
                while (c.moveToNext()) {
                    val doc = row(c)
                    yield(SafChildItem(doc.name, doc.directory, canWrite && doc.writable, doc.size, doc.modified))
                }
            }
            paginateSafChildren(path, rows, cursor, limit, providerLoading = loading, scanLimit = SCAN_LIMIT)
        } ?: throw IOException("Cannot list folder")
    }

    override fun read(path: String): ByteArray = guarded {
        val (tree, parts) = resolveGrant(path)
        val doc = descend(tree, parts)
        readText(document(tree, doc.id), doc)
    }

    /** Open under the live grant lock. The importer owns the stream and may copy binary files of any supported MIME type. */
    fun openForImport(path: String): InputStream = guarded {
        val (tree, parts) = resolveGrant(path)
        val doc = descend(tree, parts)
        if (doc.directory) fail("not_a_file", "Choose a file inside the granted folder.")
        if (doc.flags and Docs.Document.FLAG_VIRTUAL_DOCUMENT != 0)
            fail("virtual_document", "This document has no original byte stream. Export it as a file first.")
        resolver.openInputStream(document(tree, doc.id)) ?: throw IOException("Cannot open document")
    }

    override suspend fun search(query: DeviceFileSearchQuery): DeviceFileSearchResult = withContext(Dispatchers.IO) {
        val targetPath = query.paths.singleOrNull()
            ?: fail("invalid", "SAF search requires a single directory path.")
        val after = query.modifiedAfter
        val before = query.modifiedBefore
        if (query.maxDepth !in 0..10 || query.maxEntries !in 1..5000 || query.timeoutMs !in 1..5000 ||
            query.maxResults !in 1..100 ||
            (after != null && after < 0) || (before != null && before < 0) ||
            (after != null && before != null && after > before))
            fail("invalid", "Invalid search limits or modification time range.")
        val signal = CancellationSignal()
        val deadline = SystemClock.elapsedRealtime() + query.timeoutMs
        val timer = launch(Dispatchers.Default) { delay(query.timeoutMs.toLong()); signal.cancel() }
        try {
            suspendCancellableCoroutine { continuation ->
                continuation.invokeOnCancellation { signal.cancel() }
                continuation.resumeWith(runCatching { guarded { searchSingle(targetPath, query, signal, deadline) } })
            }
        } finally { timer.cancel() }
    }

    private data class SearchDirectory(val id: String, val path: String, val level: Int)

    private fun searchSingle(targetPath: String, query: DeviceFileSearchQuery, signal: CancellationSignal, deadline: Long): DeviceFileSearchResult {
        val entries = mutableListOf<DeviceFileEntry>()
        val from = query.modifiedAfter ?: Long.MIN_VALUE
        val until = query.modifiedBefore ?: Long.MAX_VALUE
        var visited = 0
        var reason: String? = null
        fun result(limit: String? = reason) = DeviceFileSearchResult(
            entries = entries,
            visited = visited,
            truncated = limit != null,
            reason = limit,
            searched = listOf(targetPath),
        )
        fun checkTime() {
            if (SystemClock.elapsedRealtime() >= deadline) throw OperationCanceledException()
            signal.throwIfCanceled()
        }
        try {
            checkTime()
            val (tree, parts) = resolveGrant(targetPath)
            val base = descend(tree, parts, signal)
            if (!base.directory) fail("not_a_directory", "Choose a directory to search.")
            val pending = ArrayDeque<SearchDirectory>()
            pending.add(SearchDirectory(base.id, targetPath, 0))
            val discovered = mutableSetOf(base.id)
            while (pending.isNotEmpty()) {
                checkTime()
                val dir = pending.removeFirst()
                val uri = Docs.buildChildDocumentsUriUsingTree(tree, dir.id)
                resolver.query(uri, columns, null, null, null, signal)?.use { cursor ->
                    if (cursor.extras.getBoolean(Docs.EXTRA_LOADING)) reason = "provider_loading"
                    val siblingNames = mutableSetOf<String>()
                    while (cursor.moveToNext()) {
                        checkTime()
                        if (visited >= query.maxEntries) return result("max_entries")
                        visited++
                        val child = row(cursor)
                        val path = childPath(dir.path, child.name)
                        if (path == null) {
                            reason = "invalid_entry_name"
                            continue
                        }
                        if (!siblingNames.add(child.name)) {
                            entries.removeAll { it.path == path }
                            pending.removeAll { it.path == path }
                            reason = "ambiguous_file"
                            continue
                        }
                        if (matchesNameAndType(child, query)) {
                            if (child.modified == null && (query.modifiedAfter != null || query.modifiedBefore != null)) {
                                reason = "modified_time_unavailable"
                            } else if (child.modified == null || child.modified in from..until) {
                                entries += DeviceFileEntry(child.name, path, child.directory, child.size, child.modified)
                                if (entries.size >= query.maxResults) return result("max_results")
                            }
                        }
                        if (child.directory && discovered.add(child.id)) {
                            if (dir.level < query.maxDepth) pending.addLast(SearchDirectory(child.id, path, dir.level + 1))
                            else if (reason == null) reason = "max_depth"
                        }
                    }
                } ?: throw IOException("Cannot search folder")
            }
            checkTime()
        } catch (_: OperationCanceledException) {
            return result("timeout")
        }
        return result()
    }

    /** Display names are a single path component. A provider-supplied slash must never address another document. */
    private fun childPath(parent: String, name: String): String? =
        if (validSafChildPath(parent, name)) "$parent/$name" else null

    private fun matchesNameAndType(doc: Doc, query: DeviceFileSearchQuery): Boolean {
        if (doc.directory && !query.includeDirectories) return false
        if (query.name?.let { !doc.name.contains(it, ignoreCase = true) } == true) return false
        val extension = query.extension
        if (!extension.isNullOrEmpty() && !doc.name.endsWith("." + extension.trimStart('.'), ignoreCase = true)) return false
        return true
    }

    override fun write(path: String, content: ByteArray, expectedHash: String?, append: Boolean): ByteArray = guarded {
        checkText(content)
        val (tree, parts) = resolveGrant(path, write = true)
        if (parts.isEmpty()) fail("not_a_file", "Choose a file inside the granted folder.")
        val parent = descend(tree, parts.dropLast(1))
        if (!parent.directory) fail("not_a_directory", "The parent must be an existing folder.")
        val name = parts.last()
        val existing = find(tree, parent.id, name)
        val old = existing?.let {
            if (!it.writable || it.directory) fail("folder_access_denied", "This file cannot be changed.")
            readText(document(tree, it.id), it)
        }
        if (old != null && (expectedHash == null || FolderFiles.hash(old) != expectedHash))
            fail("file_changed", "Read the current file and use its sha256 before updating it. Nothing was written.")
        if (old == null && expectedHash != null)
            fail("file_changed", "The previously read file no longer exists. Nothing was written.")
        val bytes = if (append && old != null) old + content else content
        checkText(bytes)
        if (existing == null && !parent.writable) fail("folder_access_denied", "This folder cannot create files.")
        // Resolve the live grant again immediately before mutation. Revocation and Mika writes share this lock.
        resolveGrant(path, write = true)
        val uri = existing?.let { document(tree, it.id) } ?: Docs.createDocument(resolver,
            document(tree, parent.id), if (name.endsWith(".md", true)) "text/markdown" else "text/plain", name)
            ?: fail("folder_write_failed", "The file could not be created.")
        try {
            if (metadata(uri).name != name) fail("folder_name_changed", "The provider changed the requested file name.")
            writeBytes(uri, bytes)
            if (!readText(uri, metadata(uri)).contentEquals(bytes)) throw IOException("Read-back mismatch")
        } catch (error: Exception) {
            // SAF has no cross-provider atomic replace. Best-effort restore, and never report a failed write as success.
            val restored = try {
                if (old == null) Docs.deleteDocument(resolver, uri)
                else { writeBytes(uri, old); readText(uri, metadata(uri)).contentEquals(old) }
            } catch (_: Exception) { false }
            fail("folder_write_failed", if (restored) "Saving failed; the previous contents were preserved."
                else "Saving failed and the file may have changed. Read it before trying again.")
        }
        bytes
    }

    private fun writeBytes(uri: Uri, bytes: ByteArray) {
        val stream = resolver.openOutputStream(uri, "wt") ?: throw IOException("No output stream")
        stream.use { it.write(bytes); it.flush() }
    }

    private fun readText(uri: Uri, doc: Doc): ByteArray {
        if (doc.directory) fail("not_a_file", "List this folder instead of reading it as a file.")
        if ((doc.size ?: 0) > FolderFiles.MAX_BYTES) fail("file_too_large", "Granted-folder text files are limited to 1 MiB.")
        val bytes = resolver.openInputStream(uri)?.use { input ->
            val out = java.io.ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                if (out.size() + n > FolderFiles.MAX_BYTES) fail("file_too_large", "Granted-folder text files are limited to 1 MiB.")
                out.write(buffer, 0, n)
            }
            out.toByteArray()
        } ?: throw IOException("No input stream")
        checkText(bytes)
        return bytes
    }

    private fun checkText(bytes: ByteArray) {
        if (bytes.size > FolderFiles.MAX_BYTES) fail("file_too_large", "Granted-folder text files are limited to 1 MiB.")
        if (bytes.any { it == 0.toByte() }) fail("not_text", "Only UTF-8 text files are supported in granted folders.")
        try { Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(bytes)) }
        catch (_: java.nio.charset.CharacterCodingException) { fail("not_text", "Only UTF-8 text files are supported in granted folders.") }
    }

    private fun resolveGrant(path: String, write: Boolean = false): Pair<Uri, List<String>> {
        val parts = FolderFiles.parts(path)
        val permission = permissions().firstOrNull { rootPath(it.uri) == "/folders/${parts.first()}" }
            ?: fail("folder_access_denied", "Folder access was removed. Ask the user to choose the folder again in Mika settings.")
        if (!permission.isReadPermission || (write && !permission.isWritePermission))
            fail("folder_access_denied", "The folder is not authorized for this operation.")
        return permission.uri to parts.drop(1)
    }

    private fun descend(tree: Uri, parts: List<String>, signal: CancellationSignal? = null): Doc {
        var doc = metadata(document(tree, Docs.getTreeDocumentId(tree)), signal)
        for (part in parts) {
            if (!doc.directory) fail("not_a_directory", "A path segment is not a folder.")
            doc = find(tree, doc.id, part, signal) ?: fail("file_not_found", "The file or folder does not exist.")
        }
        return doc
    }

    private fun find(tree: Uri, parent: String, name: String, signal: CancellationSignal? = null): Doc? {
        val uri = Docs.buildChildDocumentsUriUsingTree(tree, parent)
        // Providers may ignore the display-name filter. Check every returned row and fail closed on ambiguity.
        val args = Bundle().apply { putString(Docs.QUERY_ARG_DISPLAY_NAME, name) }
        val cursor = resolver.query(uri, columns, args, signal) ?: throw IOException("Cannot list folder")
        cursor.use {
            var match: Doc? = null
            var visited = 0
            while (cursor.moveToNext()) {
                signal?.throwIfCanceled()
                if (++visited > LOOKUP_LIMIT) fail("folder_too_large", "This folder has too many entries; choose a smaller subfolder.")
                val child = row(cursor)
                if (child.name != name) continue
                if (match != null) fail("ambiguous_file", "Several files have this name; rename them in the file manager first.")
                match = child
            }
            if (cursor.extras.getBoolean(Docs.EXTRA_LOADING)) fail("provider_loading", "The folder is still loading. Try again.")
            return match
        }
    }

    private fun metadata(uri: Uri, signal: CancellationSignal? = null): Doc = resolver.query(uri, columns, null, null, null, signal)?.use {
        if (!it.moveToFirst()) throw IOException("Missing document")
        row(it)
    } ?: throw IOException("Cannot read metadata")

    private fun row(cursor: Cursor) = Doc(
        cursor.getString(cursor.getColumnIndexOrThrow(Docs.Document.COLUMN_DOCUMENT_ID)),
        cursor.getString(cursor.getColumnIndexOrThrow(Docs.Document.COLUMN_DISPLAY_NAME)),
        cursor.getString(cursor.getColumnIndexOrThrow(Docs.Document.COLUMN_MIME_TYPE)),
        cursor.getInt(cursor.getColumnIndexOrThrow(Docs.Document.COLUMN_FLAGS)),
        cursor.optionalLong(Docs.Document.COLUMN_SIZE),
        cursor.optionalLong(Docs.Document.COLUMN_LAST_MODIFIED),
    )

    private fun Cursor.optionalLong(column: String): Long? {
        val index = getColumnIndex(column)
        return if (index < 0 || isNull(index)) null else getLong(index).takeIf { it >= 0 }
    }

    private fun permissions() = resolver.persistedUriPermissions.filter { Docs.isTreeUri(it.uri) && it.isReadPermission }
    private fun document(tree: Uri, id: String) = Docs.buildDocumentUriUsingTree(tree, id)
    private fun rootPath(uri: Uri) = "/folders/" + FolderFiles.hash(uri.toString().toByteArray()).take(24)
    private fun <T> guarded(block: () -> T): T = synchronized(lock) {
        try { block() }
        catch (e: SandboxError) { throw e }
        catch (_: SecurityException) { fail("folder_access_denied", "The folder permission was removed or the provider denied access.") }
        catch (_: IOException) { fail("folder_io", "The folder could not be accessed. Check that it is still available.") }
    }
    private fun fail(code: String, message: String): Nothing = throw SandboxError(code, message, true)

    companion object {
        private val lock = Any()
        internal const val SCAN_LIMIT = 10_000
        private const val LOOKUP_LIMIT = 10_000
        private val accessFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        private val columns = arrayOf(
            Docs.Document.COLUMN_DOCUMENT_ID,
            Docs.Document.COLUMN_DISPLAY_NAME,
            Docs.Document.COLUMN_MIME_TYPE,
            Docs.Document.COLUMN_FLAGS,
            Docs.Document.COLUMN_SIZE,
            Docs.Document.COLUMN_LAST_MODIFIED,
        )
    }
}
