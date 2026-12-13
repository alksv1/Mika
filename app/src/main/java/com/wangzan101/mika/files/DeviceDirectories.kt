package com.wangzan101.mika.files

import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.core.cap.sandbox.SandboxStatus
import com.wangzan101.mika.core.workspace.SandboxError
import com.wangzan101.mika.settings.AuthorizedDeviceDirectory
import com.wangzan101.mika.settings.DeviceDirectory

/** A live SAF tree grant snapshot used by unified directory discovery and path resolution. */
internal data class SafGrantSnapshot(
    val uri: String,
    val path: String,
    val name: String,
    val displayLocation: String?,
    val available: Boolean,
    val writable: Boolean,
    val canCreate: Boolean = available && writable,
    val providerAuthority: String? = null,
)

internal fun GrantedFolderFiles.Grant.toSnapshot() = SafGrantSnapshot(
    uri.toString(), path, name, displayLocation, available, writable, canCreate, uri.authority,
)

internal enum class DeviceDirectoryChannel { Saf, Shell, None }

/**
 * One unified phone directory discovered across live SAF grants and saved Shell entries.
 *
 * [id] always uses the `/folders/...` stable identifier format. [readable], [writable],
 * [recursive], and [status] are computed from live authorization state; [description] is strictly
 * descriptive and never grants access.
 */
internal data class UnifiedDeviceDirectory(
    val id: String,
    val name: String,
    val displayLocation: String?,
    val providerAuthority: String?,
    val description: String,
    val descriptionSource: String,
    val channel: DeviceDirectoryChannel,
    val readable: Boolean,
    val writable: Boolean,
    val recursive: Boolean,
    val status: String,
    val grantUris: List<String> = emptyList(),
    val savedPaths: List<String> = emptyList(),
)

internal enum class DevicePathOperation { List, Search, Import }

internal sealed interface ResolvedDevicePath {
    /** Access strictly through a live SAF grant. [folderPath] is `/folders/<saf-id>[/<rel>]`. */
    data class Saf(val folderPath: String) : ResolvedDevicePath

    /** Access strictly through an authorized Shell root. [physicalPath] is passed to the helper. */
    data class Shell(val physicalPath: String, val rootPath: String) : ResolvedDevicePath

    /** Explicitly denied (revoked, unavailable, unauthorized, or invalid). Never fall back. */
    data class Denied(val code: String, val message: String) : ResolvedDevicePath
}

internal fun isDeviceRootListPath(path: String?): Boolean =
    path == null || path == "/folders" || path == "/folders/"

/** Only inject SAF grants into task device-file discovery when the task can actually execute SAF tools. */
internal fun safAvailableForTask(sandboxStatus: SandboxStatus, capabilities: Set<String>?, readOnly: Boolean): Boolean =
    sandboxStatus !is SandboxStatus.Unsupported && !readOnly && (capabilities == null || "sandbox" in capabilities)

private fun preferredGrant(group: List<SafGrantSnapshot>): SafGrantSnapshot =
    group.sortedWith(
        compareByDescending<SafGrantSnapshot> { it.available }
            .thenByDescending { it.canCreate }
            .thenByDescending { it.writable },
    ).first()

private fun resolveInnermostSaf(
    target: String,
    grants: List<SafGrantSnapshot>,
    canonical: (String) -> String,
): ResolvedDevicePath? {
    val covering = grants.mapNotNull { grant -> grant.displayLocation?.let { canonical(it) to grant } }
        .filter { (loc, _) -> target == loc || target.startsWith("$loc/") }
    if (covering.isEmpty()) return null
    val maxLen = covering.maxOf { it.first.length }
    val innermost = covering.filter { it.first.length == maxLen }
    val primary = preferredGrant(innermost.map { it.second })
    if (!primary.available) {
        return ResolvedDevicePath.Denied("folder_access_denied", "Folder access is unavailable. Ask the user to choose the folder again in Mika settings.")
    }
    val folderPath = primary.path + target.removePrefix(innermost.first().first)
    return try {
        FolderFiles.parts(folderPath)
        ResolvedDevicePath.Saf(folderPath)
    } catch (e: SandboxError) {
        ResolvedDevicePath.Denied(e.code, e.message ?: e.code)
    }
}

private fun innermostUnauthorizedSavedLength(
    target: String,
    saved: List<DeviceDirectory>,
    canonical: (String) -> String,
): Int? {
    val covering = saved.map { canonical(it.path) to it }
        .filter { (loc, _) -> target == loc || target.startsWith("$loc/") }
    val maxLen = covering.maxOfOrNull { it.first.length } ?: return null
    return if (covering.filter { it.first.length == maxLen }.none { it.second.allowed }) maxLen else null
}

/**
 * Unified directory discovery over SAF grants and saved Shell entries.
 *
 * Deduplication matches only verified canonical physical locations (never folder names), folding
 * alias entries (`/sdcard/...` and `/storage/emulated/<user>/...`) into one directory. When the
 * same physical directory has both SAF and Shell authorization, it is exposed once with SAF
 * preferred, and an unavailable SAF grant never falls back to Shell.
 */
internal fun discoverDeviceDirectories(
    grants: List<SafGrantSnapshot>,
    saved: List<DeviceDirectory>,
    canonical: (String) -> String,
    shellStatus: (DeviceDirectory) -> String,
): List<UnifiedDeviceDirectory> {
    val distinctGrants = grants.distinctBy { it.uri }
    val grantsByLocation = LinkedHashMap<String, MutableList<SafGrantSnapshot>>()
    for (grant in distinctGrants) {
        val location = grant.displayLocation ?: continue
        grantsByLocation.getOrPut(canonical(location)) { mutableListOf() }.add(grant)
    }
    val savedByLocation = LinkedHashMap<String, MutableList<DeviceDirectory>>()
    for (entry in saved) savedByLocation.getOrPut(canonical(entry.path)) { mutableListOf() }.add(entry)

    val joinedUris = mutableSetOf<String>()
    val result = mutableListOf<UnifiedDeviceDirectory>()

    for ((canonicalSaved, group) in savedByLocation) {
        val shellId = FolderFiles.shellRootPath(canonicalSaved)
        val allowed = group.filter { it.allowed }
        val primarySaved = allowed.firstOrNull() ?: group.first()
        val allSavedPaths = (listOf(primarySaved.path) + group.map { it.path }).distinct()
        val desc = allowed.firstOrNull { it.description.isNotBlank() }
            ?: group.firstOrNull { it.description.isNotBlank() }
            ?: primarySaved
        val fallbackName = primarySaved.name.ifBlank { group.firstNotNullOfOrNull { it.name.takeIf(String::isNotBlank) }.orEmpty() }
        val matchingGrants = grantsByLocation[canonicalSaved]
        if (matchingGrants != null) {
            val primary = preferredGrant(matchingGrants)
            matchingGrants.forEach { joinedUris += it.uri }
            val readable = primary.available
            result += UnifiedDeviceDirectory(
                id = primary.path,
                name = if (readable && primary.name.isNotBlank()) primary.name else fallbackName.ifBlank { primary.name },
                displayLocation = primary.displayLocation ?: primarySaved.path,
                providerAuthority = primary.providerAuthority,
                description = desc.description, descriptionSource = desc.source,
                channel = DeviceDirectoryChannel.Saf,
                readable = readable, writable = readable && primary.canCreate, recursive = true,
                status = if (readable) "ok" else "folder_access_denied",
                grantUris = matchingGrants.map { it.uri }, savedPaths = allSavedPaths,
            )
        } else if (allowed.isEmpty()) {
            result += UnifiedDeviceDirectory(
                id = shellId, name = fallbackName, displayLocation = primarySaved.path, providerAuthority = null,
                description = desc.description, descriptionSource = desc.source,
                channel = DeviceDirectoryChannel.None,
                readable = false, writable = false, recursive = false, status = "denied",
                savedPaths = allSavedPaths,
            )
        } else {
            var status = "helper_unavailable"
            for (entry in allowed) {
                status = shellStatus(entry)
                if (status == "ok") break
            }
            result += UnifiedDeviceDirectory(
                id = shellId, name = fallbackName, displayLocation = primarySaved.path, providerAuthority = null,
                description = desc.description, descriptionSource = desc.source,
                channel = DeviceDirectoryChannel.Shell,
                readable = status == "ok", writable = false, recursive = allowed.any { it.includeSubdirectories }, status = status,
                savedPaths = allSavedPaths,
            )
        }
    }

    for (grant in distinctGrants) {
        if (grant.uri in joinedUris) continue
        val group = grant.displayLocation?.let { grantsByLocation[canonical(it)] }.orEmpty().ifEmpty { listOf(grant) }
        val primary = preferredGrant(group)
        group.forEach { joinedUris += it.uri }
        val readable = primary.available
        result += UnifiedDeviceDirectory(
            id = primary.path, name = primary.name,
            displayLocation = primary.displayLocation, providerAuthority = primary.providerAuthority,
            description = "", descriptionSource = "user",
            channel = DeviceDirectoryChannel.Saf,
            readable = readable, writable = readable && primary.canCreate, recursive = true,
            status = if (readable) "ok" else "folder_access_denied",
            grantUris = group.map { it.uri },
        )
    }

    return result
}

/**
 * Resolve a `/folders/...` identifier against live SAF and Shell grants.
 *
 * Non-`/folders/...` paths are rejected. Revoked or unavailable grants always fail closed and
 * never silently downgrade to a broader parent directory or to Shell.
 */
internal fun resolveDevicePath(
    path: String,
    operation: DevicePathOperation,
    grants: List<SafGrantSnapshot>,
    authorizedShell: List<AuthorizedDeviceDirectory>,
    saved: List<DeviceDirectory>,
    canonical: (String) -> String,
): ResolvedDevicePath {
    if (!FolderFiles.owns(path)) {
        return ResolvedDevicePath.Denied("invalid_folder_path", "Use a /folders identifier returned by device folder listing.")
    }
    val parts = try {
        FolderFiles.parts(path)
    } catch (e: SandboxError) {
        return ResolvedDevicePath.Denied(e.code, e.message ?: e.code)
    }
    val rootId = "/folders/${parts.first()}"
    val rel = parts.drop(1)
    if (!FolderFiles.isShellPath(path)) {
        val grant = grants.firstOrNull { it.path == rootId }
            ?: return ResolvedDevicePath.Denied("folder_access_denied", "Folder access was removed. Ask the user to choose the folder again in Mika settings.")
        if (!grant.available) {
            return ResolvedDevicePath.Denied("folder_access_denied", "Folder access is unavailable. Ask the user to choose the folder again in Mika settings.")
        }
        return ResolvedDevicePath.Saf(path)
    }
    val matches = authorizedShell.filter { FolderFiles.shellRootPath(canonical(it.path)) == rootId }
    if (matches.isEmpty()) return ResolvedDevicePath.Denied("denied", "Directory access is not authorized.")
    if (operation == DevicePathOperation.Import && rel.isEmpty()) {
        return ResolvedDevicePath.Denied("not_file", "Choose a file inside the directory.")
    }
    if (matches.none { it.includeSubdirectories }) {
        val allowedDepth = if (operation == DevicePathOperation.Import) rel.size == 1 else rel.isEmpty()
        if (!allowedDepth) return ResolvedDevicePath.Denied("denied", "Subdirectory access is not authorized for this directory.")
    }
    val root = matches.first().path.trimEnd('/')
    val canonicalRoot = canonical(root)
    val physical = if (rel.isEmpty()) root else root + "/" + rel.joinToString("/")
    val fullTarget = canonical(physical)
    resolveInnermostSaf(fullTarget, grants, canonical)?.let { return it }
    val unauthorizedLen = innermostUnauthorizedSavedLength(fullTarget, saved, canonical)
    if (unauthorizedLen != null && unauthorizedLen >= canonicalRoot.length) {
        return ResolvedDevicePath.Denied("denied", "Directory access is not authorized.")
    }
    return ResolvedDevicePath.Shell(physical, canonicalRoot)
}

/** Find an exact unified directory by its `/folders/...` identifier. */
internal fun findDeviceDirectory(path: String, directories: List<UnifiedDeviceDirectory>): UnifiedDeviceDirectory? {
    if (!FolderFiles.owns(path)) return null
    val clean = if (path.length > 1 && path.endsWith('/')) path.dropLast(1) else path
    return directories.firstOrNull { it.id == clean }
}

private fun mapDeviceResultPath(rawPath: String, canonicalBase: String, responseBase: String): String {
    val base = responseBase.trimEnd('/')
    val root = canonicalBase.trimEnd('/')
    return when {
        rawPath == root -> base
        rawPath.startsWith("$root/") -> base + rawPath.removePrefix(root)
        else -> rawPath
    }
}

/**
 * Map a Shell-returned child or search hit into its exposed path: upgrades to canonical
 * `/folders/<saf>` when covered by an available SAF grant, omits ([omitDenied] = true) entries
 * under an unavailable SAF grant or unauthorized saved dir, and re-prefixes others under [responseBase].
 */
internal fun resolveShellChildPath(
    rawPhysicalPath: String,
    canonicalBase: String,
    responseBase: String,
    shellRootCanonical: String,
    grants: List<SafGrantSnapshot>,
    saved: List<DeviceDirectory>,
    canonical: (String) -> String,
    omitDenied: Boolean,
): String? {
    val target = canonical(rawPhysicalPath)
    when (val saf = resolveInnermostSaf(target, grants, canonical)) {
        is ResolvedDevicePath.Saf -> return saf.folderPath
        is ResolvedDevicePath.Denied -> return if (omitDenied) null else mapDeviceResultPath(rawPhysicalPath, canonicalBase, responseBase)
        else -> Unit
    }
    val unauthorizedLen = innermostUnauthorizedSavedLength(target, saved, canonical)
    if (unauthorizedLen != null && unauthorizedLen >= shellRootCanonical.length) {
        return if (omitDenied) null else mapDeviceResultPath(rawPhysicalPath, canonicalBase, responseBase)
    }
    return mapDeviceResultPath(rawPhysicalPath, canonicalBase, responseBase)
}
