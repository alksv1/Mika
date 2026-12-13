package com.wangzan101.mika.core.workspace

/** A device-visible entry. [path] is an opaque `/folders/...` identifier understood by the device file port. */
data class DeviceFileEntry(
    val name: String,
    val path: String,
    val isDirectory: Boolean,
    val size: Long? = null,
    val modifiedAt: Long? = null,
    val description: String? = null,
    val displayLocation: String? = null,
    val provider: String? = null,
    val readable: Boolean? = null,
    val writable: Boolean? = null,
    val recursive: Boolean? = null,
    val remote: Boolean? = null,
)

/** A directory that was skipped or could not be accessed during discovery or search. */
data class DeviceDirectoryIssue(
    val path: String,
    val reason: String,
    val name: String? = null,
    val displayLocation: String? = null,
    val provider: String? = null,
)

data class DeviceFileImport(val path: String, val size: Long)

data class DeviceFileSearchQuery(
    val paths: List<String> = emptyList(),
    val name: String? = null,
    val extension: String? = null,
    val modifiedAfter: Long? = null,
    val modifiedBefore: Long? = null,
    val maxDepth: Int = 3,
    val maxEntries: Int = 1000,
    val timeoutMs: Int = 2000,
    val includeDirectories: Boolean = false,
    val maxResults: Int = 100,
) {
    constructor(
        path: String,
        name: String?,
        extension: String?,
        modifiedAfter: Long?,
        modifiedBefore: Long?,
        maxDepth: Int,
        maxEntries: Int,
        timeoutMs: Int,
        includeDirectories: Boolean = false,
        maxResults: Int = 100,
    ) : this(listOf(path), name, extension, modifiedAfter, modifiedBefore, maxDepth, maxEntries, timeoutMs, includeDirectories, maxResults)
}

data class DeviceFileSearchResult(
    val entries: List<DeviceFileEntry>,
    val visited: Int,
    val truncated: Boolean,
    val reason: String? = null,
    val searched: List<String> = emptyList(),
    val skipped: List<DeviceDirectoryIssue> = emptyList(),
    val failed: List<DeviceDirectoryIssue> = emptyList(),
)
