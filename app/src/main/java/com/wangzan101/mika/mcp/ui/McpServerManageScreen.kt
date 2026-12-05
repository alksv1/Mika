package com.wangzan101.mika.mcp.ui

import android.content.Intent
import android.net.Uri
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.R
import com.wangzan101.mika.i18n.AppLanguage
import com.wangzan101.mika.settings.McpServerConfig
import com.wangzan101.mika.settings.McpServerStore
import com.wangzan101.mika.ui.components.DirectionalIcon
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.InputRow
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.MikaDialog
import com.wangzan101.mika.ui.components.MikaSwitch
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaMotion
import com.wangzan101.mika.ui.theme.MikaSize
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.ui.theme.MikaType
import kotlinx.coroutines.launch
import com.wangzan101.mika.memory.ui.Link

/** 设置 › MCP 服务器 › 服务管理:查看真实工具、启停、重新测试、重新授权、替换凭据、删除。 */
@Composable
fun McpServerManageScreen(
    store: McpServerStore,
    connector: McpConnectorState,
    config: McpServerConfig,
    onEdit: () -> Unit,
    onDeleted: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    val langTag = remember(context) { AppLanguage.resolved(context).tag ?: "en" }
    val logos = remember(context) { McpLogos.load(context) }
    val servers by store.servers.collectAsState()
    val health by store.health.collectAsState()
    val current = servers.firstOrNull { it.id == config.id } ?: config
    val state = health[current.id]
    val scope = rememberCoroutineScope()
    val c = MikaTheme.colors
    val reduce = MikaTheme.reduceMotion

    var showTools by remember { mutableStateOf(false) }
    var replacing by remember { mutableStateOf(false) }
    var confirmingDelete by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var signingIn by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val isPreset = current.presetSnapshot != null
    val isOAuth = current.auth == "oauth"
    val secretFields = current.presetSnapshot?.fields?.filter { it.secret }.orEmpty()
    val address = if (current.transport == "stdio") current.command else current.url
    val logo = current.presetId?.let { logos.logo(it) }
    var secretValues by remember(current.id) { mutableStateOf(secretFields.associate { it.id to "" }) }
    var token by remember(current.id) { mutableStateOf("") }

    val statusTitle = state?.let {
        if (it.ok) stringResource(R.string.mcp_servers_status_ok, it.tools.size)
        else stringResource(R.string.mcp_servers_status_fail, it.message.orEmpty())
    } ?: address

    val toolsCount = state?.takeIf { it.ok }?.tools?.size
    val toolsAngle by animateFloatAsState(if (showTools) 90f else 0f, MikaMotion.switch(reduce), label = "tools-chevron")
    val replaceAngle by animateFloatAsState(if (replacing) 90f else 0f, MikaMotion.switch(reduce), label = "replace-chevron")

    // 「立即测试」和「查看工具」共用;执行中直接忽略重复点击。
    fun runTest() {
        if (testing) return
        testing = true
        scope.launch {
            val result = store.test(current)
            testing = false
            message = result.fold(
                onSuccess = { null },
                onFailure = { it.message ?: it.javaClass.simpleName },
            )
        }
    }

    PageScaffold(current.name, onBack, viewportModifier = Modifier.windowInsetsPadding(WindowInsets.ime)) {
        GroupCard {
            ListRow(
                logo ?: MikaIcons.Link, statusTitle, subtitle = address, first = true,
                tone = if (state?.ok == true) TileTone.Ok else TileTone.Neutral,
                brandTile = current.presetId?.let { logos.tile(it) },
            ) {
                MikaSwitch(current.enabled, { on -> store.setEnabled(current.id, on) })
            }
        }
        GroupCard {
            ListRow(
                MikaIcons.ListChecks, stringResource(R.string.mcp_connect_view_tools), first = true,
                onClick = {
                    showTools = !showTools
                    // 没有缓存就拉一次,展开后不是空白。
                    if (showTools && state == null && !testing) runTest()
                },
            ) {
                if (toolsCount != null) RowValue("$toolsCount")
                DirectionalIcon(
                    MikaIcons.Chevron, null,
                    Modifier.size(MikaSize.SmallIcon).rotate(toolsAngle), tint = c.ink3,
                )
            }
            if (showTools) {
                when {
                    testing -> ListRow(null, stringResource(R.string.mcp_servers_testing), titleColor = c.ink3)
                    state != null && !state.ok -> ListRow(
                        null, stringResource(R.string.mcp_servers_status_fail, state.message.orEmpty()),
                        titleColor = c.bad,
                    )
                    state?.tools.isNullOrEmpty() -> ListRow(
                        null, stringResource(R.string.mcp_connect_success_tools, 0), titleColor = c.ink3,
                    )
                    else -> state?.tools.orEmpty().forEach { tool -> ListRow(null, tool) }
                }
            }
        }
        GroupCard {
            ListRow(
                MikaIcons.Refresh, stringResource(R.string.mcp_manage_test), first = true,
                titleColor = c.accent,
                onClick = { if (!testing && !signingIn) runTest() },
            ) {
                if (testing) RowValue(stringResource(R.string.mcp_servers_testing))
            }
            if (isOAuth) {
                ListRow(
                    MikaIcons.Key, stringResource(R.string.mcp_manage_reauthorize), titleColor = c.accent,
                    onClick = {
                        if (!testing && !signingIn) {
                            signingIn = true
                            scope.launch {
                                val result = store.authorize(current) { link ->
                                    context.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(link))
                                            .addCategory(Intent.CATEGORY_BROWSABLE)
                                            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                                    )
                                }
                                signingIn = false
                                result.onFailure { message = it.message ?: it.javaClass.simpleName }
                            }
                        }
                    },
                ) {
                    if (signingIn) RowValue(stringResource(R.string.mcp_servers_signing_in))
                }
            }
            if (secretFields.isNotEmpty() || (!isPreset && current.auth == "token")) {
                ListRow(
                    MikaIcons.Key, stringResource(R.string.mcp_manage_replace), titleColor = c.accent,
                    onClick = { replacing = !replacing },
                ) {
                    DirectionalIcon(
                        MikaIcons.Chevron, null,
                        Modifier.size(MikaSize.SmallIcon).rotate(replaceAngle), tint = c.ink3,
                    )
                }
            }
            if (!isPreset) {
                ListRow(
                    MikaIcons.Edit, stringResource(R.string.mcp_manage_edit), titleColor = c.accent,
                    onClick = onEdit,
                ) { RowChevron() }
            }
        }
        if (replacing && (secretFields.isNotEmpty() || (!isPreset && current.auth == "token"))) {
            GroupCard {
                if (secretFields.isNotEmpty()) {
                    secretFields.forEachIndexed { i, field ->
                        InputRow(
                            label = field.label.resolve(langTag),
                            value = secretValues[field.id].orEmpty(),
                            onChange = { v -> secretValues = secretValues + (field.id to v) },
                            placeholder = stringResource(R.string.mcp_manage_replace_hint),
                            first = i == 0,
                            secret = true,
                        )
                    }
                } else {
                    InputRow(
                        label = stringResource(R.string.mcp_servers_token),
                        value = token,
                        onChange = { token = it },
                        placeholder = stringResource(R.string.mcp_manage_replace_hint),
                        first = true,
                        secret = true,
                    )
                }
                FooterNote(stringResource(R.string.mcp_manage_replace_hint))
                MikaButton(
                    stringResource(R.string.mcp_servers_save),
                    {
                        if (secretFields.isNotEmpty()) {
                            connector.replaceSecrets(current, secretValues)
                        } else {
                            if (token.isNotBlank()) store.setToken(current.id, token)
                        }
                        replacing = false
                    },
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                )
            }
        }
        message?.let { Text(it, Modifier.padding(top = 8.dp), style = MikaType.Caption, color = c.bad) }

        GroupCard(Modifier.padding(top = 8.dp)) {
            ListRow(
                MikaIcons.Trash, stringResource(R.string.mcp_servers_delete),
                titleColor = c.bad, tone = TileTone.Bad, first = true,
                onClick = { confirmingDelete = true },
            )
        }
    }

    if (confirmingDelete) {
        MikaDialog(
            onDismissRequest = { confirmingDelete = false },
            title = { Text(current.name) },
            text = { Text(stringResource(R.string.mcp_manage_delete_note)) },
            confirmButton = {
                TextButton({
                    store.remove(current.id)
                    confirmingDelete = false
                    onDeleted()
                }) { Text(stringResource(R.string.mcp_servers_delete), color = c.bad) }
            },
            dismissButton = {
                TextButton({ confirmingDelete = false }) { Text(stringResource(R.string.cancel)) }
            },
        )
    }
}
