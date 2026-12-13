package com.wangzan101.mika.settings

import android.content.Context
import android.content.SharedPreferences
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import java.util.WeakHashMap
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow

/** Only the system owns tree grants. Legacy path-based settings are deliberately ignored. */
class DeviceDirectoryStore(private val prefs: SharedPreferences) {
    data class DownloadPolicy(val enabled: Boolean, val revision: Long)

    fun download(): DownloadPolicy = synchronized(lock) {
        DownloadPolicy(prefs !in failed && prefs.getBoolean("download", false), prefs.getLong("revision", 0))
    }

    fun setDownload(enabled: Boolean) = synchronized(lock) {
        val current = download()
        if (current.enabled != enabled) save(prefs.edit().putBoolean("download", enabled).putLong("revision", current.revision + 1))
    }

    fun description(path: String): String = prefs.getString(path, null).orEmpty()

    fun updateDescription(path: String, description: String): String = synchronized(lock) {
        require(FolderFiles.parts(path).size == 1 && description.length <= 500)
        val text = description.trim()
        save(if (text.isEmpty()) prefs.edit().remove(path) else prefs.edit().putString(path, text))
        text
    }

    fun changes() = callbackFlow {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "download" || key.startsWith("/folders/")) trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        send(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    private fun save(editor: SharedPreferences.Editor) {
        // A failed commit may already have enabled access in memory.
        if (prefs in failed || !runCatching { editor.commit() }.getOrDefault(false)) {
            failed.add(prefs)
            error("Could not save folder settings")
        }
    }

    companion object {
        private val lock = Any()
        private val failed = java.util.Collections.newSetFromMap(WeakHashMap<SharedPreferences, Boolean>())
        fun get(context: Context) = DeviceDirectoryStore(
            context.applicationContext.getSharedPreferences("device_directory_hints", Context.MODE_PRIVATE),
        )
    }
}
