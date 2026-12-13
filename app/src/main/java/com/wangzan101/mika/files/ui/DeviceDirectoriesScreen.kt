package com.wangzan101.mika.files.ui

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.cap.phone.shell.HelperHub
import com.wangzan101.mika.cap.sandbox.GrantedFolderFiles
import com.wangzan101.mika.core.cap.sandbox.FolderFiles
import com.wangzan101.mika.settings.DeviceDirectorySettings
import com.wangzan101.mika.settings.DeviceDirectoryStore
import com.wangzan101.mika.ui.components.*
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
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

private data class DirectoryState(
    val grants: List<FolderGrantInfo> = emptyList(),
    val settings: DeviceDirectorySettings = DeviceDirectorySettings(),
)

/**
 * 设置 › 手机操作 › 文件夹：统一管理授权文件夹（SAF）与下载目录顶层只读开关（Shell）。
 * 「添加文件夹」走系统文件夹选择器，授权后立即可用，不再创建影子 Shell 授权或手动填写任意路径。
 * 点目录可查看/编辑/清空简介、查看位置或文档提供方、重新授权或移除。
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
    var state by remember { mutableStateOf(DirectoryState()) }
    var busy by remember { mutableStateOf(false) }
    var grantFailed by remember { mutableStateOf(false) }
    var writeFailed by remember { mutableStateOf(false) }
    var selectedPath by remember { mutableStateOf<String?>(null) }
    var editingDownloadDesc by remember { mutableStateOf(false) }

    fun load(): DirectoryState {
        val grants = folders.grants().map {
            FolderGrantInfo(it.path, it.uri.toString(), it.name, it.displayLocation, it.provider, it.available, it.writable)
        }
        return DirectoryState(grants, store.settings())
    }

    fun refresh(action: () -> Unit = {}) {
        scope.launch {
            lock.withLock {
                busy = true
                try {
                    state = withContext(Dispatchers.IO) { action(); load() }
                    grantFailed = false
                    writeFailed = false
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IllegalStateException) {
                    writeFailed = true
                } catch (_: Exception) {
                    grantFailed = true
                } finally {
                    busy = false
                }
            }
        }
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

    val rows = remember(state) { directoryRows(state.grants, state.settings.descriptions) }
    val downloadEnabled = state.settings.downloadTopLevelEnabled
    val downloadDescription = state.settings.descriptions[FolderFiles.DOWNLOAD_PATH].orEmpty()
    val selectedRow = selectedPath?.let { p -> rows.firstOrNull { it.path == p } }

    LaunchedEffect(rows, selectedPath) {
        if (selectedPath != null && rows.none { it.path == selectedPath }) selectedPath = null
    }
    LaunchedEffect(downloadEnabled) {
        if (!downloadEnabled) editingDownloadDesc = false
    }

    val c = MikaTheme.colors
    PageScaffold(stringResource(R.string.device_dirs_title), onBack) {
        GroupLabel(stringResource(R.string.device_dirs_group))
        GroupCard(note = stringResource(R.string.device_dirs_footer)) {
            rows.forEachIndexed { index, row ->
                ListRow(
                    icon = null,
                    title = row.name,
                    subtitle = row.description.ifBlank { null },
                    detail = if (row.showDisambiguator) row.locationOrProvider else null,
                    first = index == 0,
                    onClick = { selectedPath = row.path },
                ) {
                    if (row.available) {
                        RowValue(
                            stringResource(if (row.writable) R.string.folder_grant_writable else R.string.device_dirs_available),
                            ValueTone.Ok,
                        )
                    } else {
                        RowValue(stringResource(R.string.device_dirs_unreadable), ValueTone.Bad)
                    }
                }
            }
            ListRow(
                icon = null,
                title = stringResource(R.string.device_dirs_add),
                first = rows.isEmpty(),
                onClick = if (busy) null else ::pick,
            ) { RowChevron() }
        }

        GroupCard(Modifier.padding(top = 12.dp)) {
            val toggleLabel = stringResource(R.string.device_dirs_download_toggle)
            fun toggleDownload(next: Boolean) {
                refresh {
                    store.setDownloadTopLevelEnabled(next)
                    hub.syncDeviceFiles()
                }
            }
            ListRow(
                icon = null,
                title = toggleLabel,
                detail = if (downloadEnabled && shell == null) stringResource(R.string.device_dirs_download_need_helper) else null,
                detailColor = c.warn,
                note = stringResource(R.string.device_dirs_download_desc),
                first = true,
                onClick = if (busy) null else ({ toggleDownload(!downloadEnabled) }),
                modifier = Modifier.testTag("device-dirs-download-toggle"),
            ) {
                MikaSwitch(
                    checked = downloadEnabled,
                    onCheckedChange = ::toggleDownload,
                    enabled = !busy,
                    modifier = Modifier.semantics { contentDescription = toggleLabel },
                )
            }
            if (downloadEnabled) {
                ListRow(
                    icon = null,
                    title = stringResource(R.string.device_dirs_description),
                    subtitle = downloadDescription.ifBlank { null },
                    onClick = if (busy) null else ({ editingDownloadDesc = true }),
                    modifier = Modifier.testTag("device-dirs-download-desc"),
                ) {
                    if (downloadDescription.isBlank()) {
                        RowValue(stringResource(R.string.device_dirs_description_empty), ValueTone.Plain)
                    }
                    RowChevron()
                }
            }
        }

        if (grantFailed) FooterNote(stringResource(R.string.folder_grant_error), color = c.bad)
        if (writeFailed) FooterNote(stringResource(R.string.device_dirs_write_failed), color = c.bad)
    }

    selectedRow?.let { row ->
        var draft by remember(row.path) { mutableStateOf(row.description) }
        MikaDialog(
            onDismissRequest = { selectedPath = null },
            title = { Text(row.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    row.locationOrProvider?.let { Text(it, style = MikaType.Caption, color = c.ink3) }
                    if (!row.available) {
                        Text(stringResource(R.string.device_dirs_unreadable), style = MikaType.Caption, color = c.bad)
                    }
                    MikaTextField(
                        value = draft,
                        onValueChange = { draft = it.take(DeviceDirectoryStore.MAX_DESCRIPTION_LENGTH) },
                        modifier = Modifier.fillMaxWidth().testTag("device-dirs-description-input"),
                        label = { Text(stringResource(R.string.device_dirs_description)) },
                        placeholder = { Text(stringResource(R.string.device_dirs_description_hint)) },
                        trailingIcon = if (draft.isNotEmpty()) {
                            { FieldClearButton(stringResource(R.string.clear), { draft = "" }) }
                        } else null,
                        maxLines = 3,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MikaButton(
                            text = stringResource(R.string.device_dirs_reauthorize),
                            onClick = {
                                selectedPath = null
                                pick()
                            },
                            kind = ButtonKind.Tonal,
                            size = ButtonSize.Small,
                            enabled = !busy,
                        )
                        TextButton(
                            onClick = {
                                selectedPath = null
                                refresh {
                                    folders.revoke(Uri.parse(row.uri))
                                    store.removeDescription(row.path)
                                }
                            },
                            enabled = !busy,
                        ) {
                            Text(stringResource(R.string.device_dirs_remove), color = c.bad)
                        }
                    }
                }
            },
            confirmButton = {
                TextButton({
                    val value = draft
                    selectedPath = null
                    refresh { store.setDescription(row.path, value) }
                }) { Text(stringResource(R.string.device_dirs_save)) }
            },
            dismissButton = {
                TextButton({ selectedPath = null }) { Text(stringResource(R.string.device_dirs_cancel)) }
            },
        )
    }

    if (editingDownloadDesc && downloadEnabled) {
        var draft by remember(downloadDescription) { mutableStateOf(downloadDescription) }
        MikaDialog(
            onDismissRequest = { editingDownloadDesc = false },
            title = { Text("Download") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(store.downloadPhysicalPath(), style = MikaType.Caption, color = c.ink3)
                    MikaTextField(
                        value = draft,
                        onValueChange = { draft = it.take(DeviceDirectoryStore.MAX_DESCRIPTION_LENGTH) },
                        modifier = Modifier.fillMaxWidth().testTag("device-dirs-download-description-input"),
                        label = { Text(stringResource(R.string.device_dirs_description)) },
                        placeholder = { Text(stringResource(R.string.device_dirs_description_hint)) },
                        trailingIcon = if (draft.isNotEmpty()) {
                            { FieldClearButton(stringResource(R.string.clear), { draft = "" }) }
                        } else null,
                        maxLines = 3,
                    )
                }
            },
            confirmButton = {
                TextButton({
                    val value = draft
                    editingDownloadDesc = false
                    refresh { store.setDescription(FolderFiles.DOWNLOAD_PATH, value) }
                }) { Text(stringResource(R.string.device_dirs_save)) }
            },
            dismissButton = {
                TextButton({ editingDownloadDesc = false }) { Text(stringResource(R.string.device_dirs_cancel)) }
            },
        )
    }
}
