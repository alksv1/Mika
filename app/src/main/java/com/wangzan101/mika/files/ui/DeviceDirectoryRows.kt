package com.wangzan101.mika.files.ui

/** A persisted SAF folder grant as shown on the Device folders settings screen. */
internal data class FolderGrantInfo(
    val path: String,
    val uri: String,
    val name: String,
    val displayLocation: String?,
    val provider: String?,
    val available: Boolean,
    val writable: Boolean,
)

/** One SAF folder row on the settings page. Grants are never merged by folder name. */
internal data class DirectoryRow(
    val path: String,
    val uri: String,
    val name: String,
    val description: String,
    val locationOrProvider: String?,
    val showDisambiguator: Boolean,
    val available: Boolean,
    val writable: Boolean,
)

/** Builds settings rows from live SAF grants and `/folders/...`-keyed descriptions, disambiguating duplicate names. */
internal fun directoryRows(
    grants: List<FolderGrantInfo>,
    descriptions: Map<String, String>,
): List<DirectoryRow> {
    val nameCounts = grants.groupingBy { it.name }.eachCount()
    return grants.map { grant ->
        val locationOrProvider = grant.displayLocation ?: grant.provider
        DirectoryRow(
            path = grant.path,
            uri = grant.uri,
            name = grant.name,
            description = descriptions[grant.path].orEmpty(),
            locationOrProvider = locationOrProvider,
            showDisambiguator = (nameCounts[grant.name] ?: 0) > 1 && !locationOrProvider.isNullOrBlank(),
            available = grant.available,
            writable = grant.available && grant.writable,
        )
    }
}
