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
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.files.UnifiedDeviceDirectory
import com.wangzan101.mika.files.discoverDeviceDirectories
import com.wangzan101.mika.files.toSnapshot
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

/**
 * 设置 › 手机操作 › 文件夹:Mika 能读的文件夹。聊天和任务里从手机存储挑文件复制进来一直可以,不在这里开关。「添加文件夹」打开系统的文件夹选择器,要读写两项,持久保存系统实际给的(任何安卓手机都能读,
 * 提供方允许时还能保存)。内置助手连着时还可以手动填写路径(如选择器选不了的 /sdcard/Download),只经助手读取。
 */
@Composable
fun DeviceDirectoriesScreen(
    store: DeviceDirectoryStore,
    hub: HelperHub,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val folders = remember(context) { GrantedFolderFiles(context.applicationContext) }
    val scope = rememberCoroutineScope()
    val lock = remember { Mutex() }
    val shell by hub.shell.collectAsState()
    var rows by remember { mutableStateOf<List<UnifiedDeviceDirectory>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var grantFailed by remember { mutableStateOf(false) }
    var writeFailed by remember { mutableStateOf(false) }
    var selected by remember { mutableStateOf<UnifiedDeviceDirectory?>(null) }
    var typing by remember { mutableStateOf(false) }

    fun load(): List<UnifiedDeviceDirectory> = discoverDeviceDirectories(
        grants = folders.grants().map { it.toSnapshot() },
        saved = store.directories(),
        canonical = store::canonical,
        shellStatus = { d ->
            if (hub.shell.value == null) "helper_unavailable"
            else try { hub.listFiles(d.path, null, 1).getString("status") ?: "helper_error" }
            catch (_: Exception) { "helper_unavailable" }
        },
    )
    fun refresh(action: () -> Unit = {}) {
        scope.launch { lock.withLock {
            busy = true
            try {
                rows = withContext(Dispatchers.IO) { action(); load() }
                grantFailed = false
                writeFailed = false
            } catch (e: CancellationException) { throw e }
            catch (_: IllegalStateException) { writeFailed = true }
            catch (_: Exception) { grantFailed = true }
            finally { busy = false }
        } }
    }
    val picker = rememberLauncherForActivityResult(remember { FolderGrantPicker(write = true) }) { result ->
        if (result != null) refresh {
            folders.authorize(result.first, result.second)
        }
    }
    fun pick() {
        try { picker.launch(Unit) } catch (_: ActivityNotFoundException) { grantFailed = true }
    }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { refresh() }
    LaunchedEffect(shell) { refresh() }

    PageScaffold(stringResource(R.string.device_dirs_title), onBack) {
        GroupLabel(stringResource(R.string.device_dirs_group))
        GroupCard(note = stringResource(R.string.device_dirs_footer)) {
            rows.forEachIndexed { index, row ->
                ListRow(null, row.name, if (row.recursive) stringResource(R.string.device_dirs_recursive) else null,
                    first = index == 0, onClick = { selected = row }) {
                    if (row.readable) {
                        RowValue(stringResource(if (row.writable) R.string.folder_grant_writable else R.string.device_dirs_available), ValueTone.Ok)
                    } else {
                        RowValue(stringResource(R.string.device_dirs_unreadable), ValueTone.Bad)
                        TextButton(enabled = !busy, onClick = ::pick) { Text(stringResource(R.string.device_dirs_repick)) }
                    }
                }
            }
            ListRow(null, stringResource(R.string.device_dirs_add), first = rows.isEmpty(), onClick = if (busy) null else ::pick) { RowChevron() }
            if (shell != null) ListRow(null, stringResource(R.string.device_dirs_manual), onClick = if (busy) null else ({ typing = true })) { RowChevron() }
        }
        if (grantFailed) FooterNote(stringResource(R.string.folder_grant_error))
        if (writeFailed) FooterNote(stringResource(R.string.device_dirs_write_failed))
    }
    if (typing) {
        var path by remember { mutableStateOf("") }
        var invalid by remember { mutableStateOf(false) }
        MikaDialog(
            onDismissRequest = { typing = false },
            title = { Text(stringResource(R.string.device_dirs_manual)) },
            text = {
                Column {
                    MikaTextField(path, { path = it.take(1024); invalid = false }, Modifier.fillMaxWidth(),
                        placeholder = { Text("/sdcard/Download") }, singleLine = true)
                    if (invalid) Text(stringResource(R.string.device_dirs_path_invalid))
                }
            },
            confirmButton = {
                TextButton({
                    val clean = path.trim().trimEnd('/')
                    if (!store.accepts(clean)) invalid = true
                    else {
                        typing = false
                        refresh { store.add(clean, clean.substringAfterLast('/')) }
                    }
                }) { Text(stringResource(R.string.device_dirs_save)) }
            },
            dismissButton = { TextButton({ typing = false }) { Text(stringResource(R.string.device_dirs_cancel)) } },
        )
    }
    selected?.let { row ->
        val detail = row.displayLocation ?: row.providerAuthority
        MikaDialog(
            onDismissRequest = { selected = null },
            title = { Text(row.name) },
            text = detail?.let { location -> { Text(location) } },
            confirmButton = {
                TextButton({
                    selected = null
                    refresh {
                        row.grantUris.forEach { folders.revoke(Uri.parse(it)) }
                        row.savedPaths.forEach(store::remove)
                    }
                }) { Text(stringResource(R.string.device_dirs_remove)) }
            },
            dismissButton = { TextButton({ selected = null }) { Text(stringResource(R.string.device_dirs_cancel)) } },
        )
    }
}
