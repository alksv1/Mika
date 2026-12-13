package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.ui.components.MikaSwitch
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.wangzan101.mika.R
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.core.device.shell.HelperRestart
import com.wangzan101.mika.core.device.shell.ShellTransport
import com.wangzan101.mika.ui.components.SelectChip
import com.wangzan101.mika.ui.components.MikaDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.Problem
import com.wangzan101.mika.settings.SystemStatus
import com.wangzan101.mika.ui.components.FooterNote
import com.wangzan101.mika.ui.components.DetailNote
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.TileTone
import com.wangzan101.mika.ui.components.ValueTone
import com.wangzan101.mika.ui.components.focusHighlightTarget
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme
import com.wangzan101.mika.memory.ui.Link

/**
 * 设置 › 手机操作:Mika 经什么操作这台手机(无障碍、内置助手、手机数据、文件夹)、怎么保持在线、操作时的行为。
 * 内置助手怎么连的在 [HelperScreen]。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PhoneOpsScreen(
    status: SystemStatus,
    androidRelease: String,
    onProblem: (Problem) -> Unit,
    onBack: () -> Unit,
    /** 内置助手页:状态、无线调试、其他启动方式、解除配对都在那页。 */
    onOpenHelper: () -> Unit = {},
    onRefreshShizuku: () -> Unit = {},
    /** 「自动跳过开屏广告」:你自己打开 App 时 Mika 经无障碍替你点跳过,放在「平时」一组;为空时不显示。 */
    splashSkip: Boolean = true,
    onSplashSkip: ((Boolean) -> Unit)? = null,
    /** Mika 能读的文件夹(名字);为空时不显示这一行。 */
    folders: List<String>? = null,
    onOpenFolders: () -> Unit = {},
    /** 「保持在线」一组;安卓 12 以上才有,由设置页给进来(要接真实的手机服务)。 */
    keepOnline: (@Composable () -> Unit)? = null,
    scrollState: ScrollState = rememberScrollState(),
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { onRefreshShizuku() }
    val check = Prerequisites.check(status, hasMainModel = true)
    // 从上往下:能不能用(状态)→ 能多做什么(手机数据)→ 怎么保持在线 → 平时顺手做的(跳过开屏广告);怎么连上的在内置助手页
    PageScaffold(stringResource(R.string.settings_phone_ops), onBack, scrollState = scrollState) {
        val modern = status.sdkInt >= Prerequisites.MIN_SDK
        // 一组说清 Mika 经什么操作这台手机:无障碍(界面)、内置助手(shell)、手机数据(直接读写)
        GroupLabel(stringResource(R.string.phone_ops_group_how))
        GroupCard {
            val (a11yText, a11yTone) = StatusCopy.accessibilityValue(status.accessibility)
            ListRow(
                MikaIcons.Hand, stringResource(R.string.settings_a11y), first = true,
                onClick = check.problems.firstOrNull { it is Problem.Accessibility }?.let { { onProblem(it) } },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.ACCESSIBILITY),
            ) { RowValue(a11yText, a11yTone) }
            // 安卓 12 以下手机功能不可用,不列这一行(系统版本那一行已说明)
            if (modern) {
                val helper = status.builtinShell
                val (hText, hTone) = PhoneSetupCopy.statusValue(helper)
                // 连上了顺带写经哪条路连的;App 别处都叫它「内置助手」,不和页面标题「手机操作」撞名
                val via = if (helper == BuiltinShellStatus.Running) helperChannel(status) else null
                ListRow(
                    MikaIcons.Link, stringResource(R.string.selfcheck_check_helper),
                    // 右边的值已说明状态;下面一行:连不上时说原因,连上了写经哪条路连的(放右边会被截断)
                    if (helper is BuiltinShellStatus.Failed) PhoneSetupCopy.failure(helper.reason).title else via,
                    tone = if (hTone == ValueTone.Bad) TileTone.Bad else TileTone.Neutral,
                    // 点进内置助手页:状态、修复、怎么连的都在那页
                    onClick = onOpenHelper,
                    modifier = Modifier.testTag("phone-helper"),
                ) {
                    RowValue(hText, hTone)
                    RowChevron()
                }
                PhoneDataRow(helperReady = helper == BuiltinShellStatus.Running, onOpenHelper = onOpenHelper)
            }
            folders?.let { names ->
                ListRow(
                    MikaIcons.Folder, stringResource(R.string.device_dirs_entry),
                    names.joinToString(stringResource(R.string.phone_data_list_separator)).ifEmpty { null },
                    onClick = onOpenFolders, modifier = Modifier.testTag("phone-folders"),
                ) { RowChevron() }
            }
            // 系统版本只在有话要说时出现:太旧用不了,或切 App 时可能抢焦点
            val tooOld = !modern
            val focusWarning = Problem.FocusMayLeak in check.problems
            if (tooOld || focusWarning) {
                ListRow(
                    MikaIcons.Phone, stringResource(R.string.settings_system_version),
                    stringResource(if (tooOld) R.string.settings_android else R.string.settings_android_focus, androidRelease),
                    onClick = { onProblem(if (tooOld) Problem.SystemTooOld else Problem.FocusMayLeak) },
                ) {
                    if (tooOld) RowValue(stringResource(R.string.pill_unsupported), ValueTone.Bad)
                    else RowValue(stringResource(R.string.pill_available), ValueTone.Plain)
                }
            }
        }
        if (modern) keepOnline?.invoke()
        if (modern) {
            onSplashSkip?.let { change ->
                GroupLabel(stringResource(R.string.phone_ops_group_during))
                GroupCard {
                    val label = stringResource(R.string.settings_splash_skip)
                    ListRow(
                        MikaIcons.TouchControl, label, stringResource(R.string.settings_splash_skip_sub), first = true,
                        onClick = { change(!splashSkip) },
                        modifier = Modifier.focusHighlightTarget(SettingsFocusKey.SPLASH_SKIP),
                    ) {
                        MikaSwitch(splashSkip, change, Modifier.semantics { contentDescription = label })
                    }
                }
            }
        }
    }
}

// ---------- 通知 ----------

/** 内置助手此刻经哪条路连着(手机操作页和内置助手页共用):Shizuku 就绪且没限定只用无线调试时走它,否则看它是怎么起的;说不准就不写。 */
@Composable
internal fun helperChannel(status: SystemStatus): String? = when {
    status.shizuku.ready && status.shellTransport != ShellTransport.WirelessDebugging -> stringResource(R.string.phone_transport_shizuku)
    status.helperRestart == HelperRestart.Wireless -> stringResource(R.string.phone_transport_wireless)
    status.helperRestart == HelperRestart.UsbCommand || status.helperRestart == HelperRestart.LocalPort -> stringResource(R.string.phone_via_usb)
    else -> null
}
