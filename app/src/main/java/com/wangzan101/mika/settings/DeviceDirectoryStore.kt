package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import java.util.WeakHashMap
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.serialization.json.*

data class AuthorizedDeviceDirectory(val path: String, val includeSubdirectories: Boolean)
data class DeviceDirectoryAuthorizationSnapshot(val revision: Long, val directories: List<AuthorizedDeviceDirectory>)

/** Persisted device folder preferences: the Download top-level toggle and single-field descriptions keyed by `/folders/...`. */
data class DeviceDirectorySettings(
    val downloadTopLevelEnabled: Boolean = false,
    val descriptions: Map<String, String> = emptyMap(),
)

class DeviceDirectoryStore(private val prefs: SharedPreferences, private val userId: Int = 0) {
    private val syncState = synchronized(lock) { syncStates.getOrPut(prefs) { MutableStateFlow<Long?>(null) } }

    fun settings(): DeviceDirectorySettings = synchronized(lock) {
        val state = read()
        DeviceDirectorySettings(state.downloadTopLevelEnabled, state.descriptions)
    }

    fun downloadTopLevelEnabled(): Boolean = synchronized(lock) { read().downloadTopLevelEnabled }

    fun setDownloadTopLevelEnabled(enabled: Boolean) = synchronized(lock) {
        val current = read()
        if (current.downloadTopLevelEnabled == enabled) return@synchronized
        write(current.copy(downloadTopLevelEnabled = enabled), bumpRevision = true)
    }

    fun descriptions(): Map<String, String> = synchronized(lock) { read().descriptions }

    fun description(path: String): String = synchronized(lock) {
        read().descriptions[normalizeRoot(path)].orEmpty()
    }

    /** Set or clear (when blank) the single description field for a stable `/folders/<id>` root. */
    fun setDescription(path: String, description: String): String = synchronized(lock) {
        val key = requireRoot(path)
        require(description.length <= MAX_DESCRIPTION_LENGTH) { "Description too long" }
        val trimmed = description.trim()
        val current = read()
        val next = if (trimmed.isEmpty()) current.descriptions - key else current.descriptions + (key to trimmed)
        if (next != current.descriptions) {
            write(current.copy(descriptions = next), bumpRevision = false)
        }
        trimmed
    }

    fun removeDescription(path: String) = synchronized(lock) {
        val key = normalizeRoot(path)
        val current = read()
        if (key in current.descriptions) {
            write(current.copy(descriptions = current.descriptions - key), bumpRevision = false)
        }
    }

    /** Physical path of this user's Download directory for the built-in helper's top-level-only policy. */
    fun downloadPhysicalPath(): String = "/storage/emulated/$userId/Download"

    /** An atomic, persisted policy snapshot for the phone helper: only Download top-level when enabled, else empty. */
    fun authorizationSnapshot(): DeviceDirectoryAuthorizationSnapshot = synchronized(lock) {
        val state = read()
        val dirs = if (state.downloadTopLevelEnabled) {
            listOf(AuthorizedDeviceDirectory(downloadPhysicalPath(), includeSubdirectories = false))
        } else {
            emptyList()
        }
        DeviceDirectoryAuthorizationSnapshot(state.revision, dirs)
    }

    /** Process-local acknowledgement; null means no bridge has confirmed a policy. */
    fun syncedRevision() = syncState.asStateFlow()

    /** Call only after the bridge has applied this revision. Returns false for an outdated snapshot. */
    fun acknowledgeSynced(revision: Long): Boolean = synchronized(lock) {
        if (read().revision != revision) return@synchronized false
        syncState.value = revision
        true
    }

    /** Call when the bridge is disconnected or its applied policy is unknown. */
    fun clearSync() = synchronized(lock) { syncState.value = null }

    fun changes() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == KEY) trySend(settings())
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(settings())
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.distinctUntilChanged()

    private data class StoredState(
        val revision: Long,
        val downloadTopLevelEnabled: Boolean,
        val descriptions: Map<String, String>,
    )

    private fun normalizeRoot(path: String): String = path.trim().trimEnd('/')

    private fun requireRoot(path: String): String {
        val clean = normalizeRoot(path)
        val parts = try { FolderFiles.parts(clean) } catch (e: Exception) {
            throw IllegalArgumentException("Invalid folder identifier", e)
        }
        require(parts.size == 1) { "Only root /folders identifiers are supported" }
        return clean
    }

    private fun read(): StoredState {
        check(prefs !in failedWrites) { "Directory settings could not be saved; restart to reload them" }
        val saved = prefs.getString(KEY, null) ?: return StoredState(0L, false, emptyMap())
        val root = try { Json.parseToJsonElement(saved) } catch (_: Exception) {
            // Corrupt legacy preferences: recover safely with defaults rather than crashing.
            return StoredState(0L, false, emptyMap())
        }
        // Phase 1 stored a bare array of physical paths; ignore safely on upgrade.
        if (root !is JsonObject) return StoredState(0L, false, emptyMap())
        val schema = root["schemaVersion"]?.jsonPrimitive?.intOrNull ?: 1
        check(schema <= SCHEMA_VERSION) { "Unsupported directory settings schema" }
        val revision = root["revision"]?.jsonPrimitive?.longOrNull?.takeIf { it >= 0 } ?: 0L
        if (schema < SCHEMA_VERSION) {
            // Schema v1 stored arbitrary physical Shell paths; ignore them and advance revision so a live helper drops stale roots.
            val nextRevision = if (revision < Long.MAX_VALUE) revision + 1 else revision
            return StoredState(nextRevision, false, emptyMap())
        }
        val download = root["downloadTopLevelEnabled"]?.jsonPrimitive?.booleanOrNull ?: false
        val descriptions = buildMap {
            val obj = root["descriptions"] as? JsonObject ?: return@buildMap
            for ((k, v) in obj) {
                val text = (v as? JsonPrimitive)?.takeIf { it.isString }?.content?.trim().orEmpty()
                if (text.isEmpty() || text.length > MAX_DESCRIPTION_LENGTH) continue
                val clean = runCatching { requireRoot(k) }.getOrNull() ?: continue
                put(clean, text)
            }
        }
        return StoredState(revision, download, descriptions)
    }

    private fun write(next: StoredState, bumpRevision: Boolean) {
        val revision = if (bumpRevision) {
            check(next.revision < Long.MAX_VALUE) { "Directory revision exhausted" }
            next.revision + 1
        } else {
            next.revision
        }
        val data = buildJsonObject {
            put("schemaVersion", SCHEMA_VERSION)
            put("revision", revision)
            put("downloadTopLevelEnabled", next.downloadTopLevelEnabled)
            put("descriptions", buildJsonObject {
                next.descriptions.toSortedMap().forEach { (k, v) -> put(k, v) }
            })
        }
        if (bumpRevision) syncState.value = null
        val committed = try {
            prefs.edit().putString(KEY, data.toString()).commit()
        } catch (e: Exception) {
            failedWrites.add(prefs)
            throw IllegalStateException("Could not save directory settings", e)
        }
        if (!committed) {
            failedWrites.add(prefs)
            throw IllegalStateException("Could not save directory settings")
        }
    }

    companion object {
        const val MAX_DESCRIPTION_LENGTH = 500
        private const val SCHEMA_VERSION = 2
        private const val KEY = "directories"
        private val lock = Any()
        private val syncStates = WeakHashMap<SharedPreferences, MutableStateFlow<Long?>>()
        private val failedWrites = java.util.Collections.newSetFromMap(WeakHashMap<SharedPreferences, Boolean>())

        fun get(context: Context) = DeviceDirectoryStore(
            context.applicationContext.getSharedPreferences("device_directory_hints", Context.MODE_PRIVATE),
            android.os.Process.myUid() / 100000,
        )
    }
}
