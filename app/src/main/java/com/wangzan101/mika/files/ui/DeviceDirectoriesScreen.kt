package com.wangzan101.mika.files.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.ui.components.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** OpenDocumentTree drops result flags. Only persist what both the user and the provider allowed. */
internal class FolderGrantPicker(write: Boolean) : ActivityResultContract<Unit, Pair<Uri, Int>?>() {
    private val modes = Intent.FLAG_GRANT_READ_URI_PERMISSION or (if (write) Intent.FLAG_GRANT_WRITE_URI_PERMISSION else 0)
    override fun createIntent(context: Context, input: Unit) = Intent(Intent.ACTION_OPEN_DOCUMENT_TREE)
        .addFlags(modes or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION or Intent.FLAG_GRANT_PREFIX_URI_PERMISSION)
    override fun parseResult(resultCode: Int, intent: Intent?): Pair<Uri, Int>? {
        if (resultCode != Activity.RESULT_OK || intent == null) return null
        return intent.data?.let { it to (intent.flags and modes) }
    }
}

@Composable
fun DeviceDirectoriesScreen(store: DeviceDirectoryStore, hub: HelperHub, onBack: () -> Unit) {
    val context = LocalContext.current
    val folders = remember(context) { GrantedFolderFiles(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val lock = remember { Mutex() }
    val shell by hub.shell.collectAsState()
    var grants by remember { mutableStateOf<List<GrantedFolderFiles.Grant>>(emptyList()) }
    var download by remember { mutableStateOf(store.download().enabled) }
    var descriptions by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var selected by remember { mutableStateOf<String?>(null) }
    var replacing by rememberSaveable { mutableStateOf<String?>(null) }

    fun refresh(reloadGrants: Boolean = true, action: () -> Unit = {}) {
        scope.launch { lock.withLock {
            busy = true
            try {
                withContext(Dispatchers.IO) { action() }
                if (reloadGrants) grants = withContext(Dispatchers.IO) { folders.grants() }
                error = null
            } catch (e: CancellationException) { throw e }
            catch (_: IllegalStateException) { error = R.string.device_dirs_write_failed }
            catch (_: Exception) { error = R.string.folder_grant_error }
            finally { busy = false }
        } }
    }
    val picker = rememberLauncherForActivityResult(remember { FolderGrantPicker(write = true) }) { result ->
        val old = grants.find { it.path == replacing }
        replacing = null
        if (result != null) refresh {
            folders.authorize(result.first, result.second)
            if (old != null && old.uri != result.first) {
                folders.revoke(old.uri)
                store.updateDescription(old.path, "")
            }
        }
    }
    fun pick(path: String? = null) {
        replacing = path
        try { picker.launch(Unit) } catch (_: ActivityNotFoundException) { error = R.string.folder_grant_error }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
    LaunchedEffect(grants) {
        store.changes().collect {
            download = store.download().enabled
            descriptions = (grants.map { it.path } + FolderFiles.DOWNLOAD).associateWith(store::description)
        }
    }
    val selectedGrant = grants.find { it.path == selected }
    val selectedDownload = selected == FolderFiles.DOWNLOAD && download
    LaunchedEffect(selectedGrant, selectedDownload, selected) {
        if (selectedGrant == null && !selectedDownload) selected = null
    }
    PageScaffold(stringResource(R.string.device_dirs_title), onBack) {
        GroupLabel(stringResource(R.string.device_dirs_group))
        GroupCard(note = stringResource(R.string.device_dirs_footer)) {
            grants.forEachIndexed { index, grant ->
                val status = when {
                    !grant.available -> R.string.device_dirs_unreadable
                    grant.writable -> R.string.folder_grant_writable
                    else -> R.string.device_dirs_available
                }
                ListRow(null, grant.name, descriptions[grant.path]?.take(100), first = index == 0,
                    detail = grant.displayLocation, onClick = { selected = grant.path }) {
                    RowValue(stringResource(status), if (grant.available) ValueTone.Ok else ValueTone.Bad)
                    RowChevron()
                }
            }
            ListRow(null, stringResource(R.string.device_dirs_add), first = grants.isEmpty(),
                onClick = if (busy) null else ({ pick() })) { RowChevron() }
        }
        GroupCard(note = stringResource(R.string.device_dirs_download_note)) {
            val change: (Boolean) -> Unit = { enabled ->
                refresh(reloadGrants = false) {
                    store.setDownload(enabled)
                    hub.syncDownload()
                }
            }
            ListRow(null, stringResource(R.string.device_dirs_download), first = true,
                detail = if (download && shell == null) stringResource(R.string.device_dirs_disconnected) else null,
                detailColor = MikaTheme.colors.warn, onClick = { change(!download) }) {
                MikaSwitch(download, change)
            }
            if (download) ListRow(null, "Download", descriptions[FolderFiles.DOWNLOAD]?.take(100),
                onClick = { selected = FolderFiles.DOWNLOAD }) {
                RowValue(stringResource(R.string.device_dirs_available))
                RowChevron()
            }
        }
        error?.let { FooterNote(stringResource(it)) }
    }
    val path = selected ?: return
    if (selectedGrant == null && !selectedDownload) return
    var description by remember(path, descriptions[path]) { mutableStateOf(descriptions[path].orEmpty()) }
    MikaDialog(
        onDismissRequest = { selected = null },
        title = { Text(selectedGrant?.name ?: "Download") },
        text = {
            Column {
                selectedGrant?.let { Text(it.displayLocation) }
                MikaTextField(description, { description = it.take(500) }, Modifier.fillMaxWidth(),
                    label = { Text(stringResource(R.string.device_dirs_description)) }, maxLines = 5)
                if (selectedGrant != null) {
                    TextButton({ selected = null; pick(path) }, enabled = !busy) { Text(stringResource(R.string.device_dirs_repick)) }
                    TextButton({
                        selected = null
                        refresh {
                            folders.revoke(selectedGrant.uri)
                            store.updateDescription(path, "")
                        }
                    }, enabled = !busy) { Text(stringResource(R.string.device_dirs_remove), color = MikaTheme.colors.bad) }
                }
            }
        },
        confirmButton = {
            TextButton({
                selected = null
                refresh(reloadGrants = false) { store.updateDescription(path, description) }
            }, enabled = !busy) { Text(stringResource(R.string.device_dirs_save)) }
        },
        dismissButton = { TextButton({ selected = null }) { Text(stringResource(R.string.device_dirs_cancel)) } },
    )
}
