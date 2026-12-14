package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.ui.components.MikaSwitch
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.contentDescription
import com.wangzan101.mika.R
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.layout.Box
import com.wangzan101.mika.ui.components.StateCard
import com.wangzan101.mika.ui.components.MikaButton
import com.wangzan101.mika.ui.components.ButtonKind
import com.wangzan101.mika.ui.components.ButtonSize
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.testTag
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.padding
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.wangzan101.mika.core.device.shell.HelperRestart
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.wangzan101.mika.core.device.shell.BuiltinShellStatus
import com.wangzan101.mika.settings.Prerequisites
import com.wangzan101.mika.settings.Problem
import com.wangzan101.mika.settings.SystemStatus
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
import com.wangzan101.mika.memory.ui.Link

/**
 * 设置 › 手机操作:一页说完,不再分二级页。从上往下:
 * - 状态卡:无障碍、内置助手、系统版本合在一起说,就绪写经哪条路连着;有问题写哪里坏了,给和设置首页同一个修复按钮。
 * - 连接方式:无线调试(写配对状态,点了重新配对)、用电脑启动(点开显示命令)、Shizuku(点了授权或看教程)、root。
 *   Shizuku 不用选:装好并授权就优先用,用不了退回无线调试。断开在系统的无线调试、Shizuku 里做,这里不放。
 * - 平时:自动跳过开屏广告。
 * - 文件夹:Mika 能读的文件夹。
 * 保持在线那几项(替我打开无障碍、不受省电限制、重启后自动恢复、自动打开无线调试)一直开着,不给开关;
 * 手机数据的权限连上后自动补齐,也不占一行。
 */
@Composable
fun PhoneOpsScreen(
    status: SystemStatus,
    androidRelease: String,
    onProblem: (Problem) -> Unit,
    onBack: () -> Unit,
    onRefreshShizuku: () -> Unit = {},
    /** 无线调试一行:点了重新配对。 */
    onRepair: () -> Unit = {},
    rootPresent: Boolean = false,
    /** 「用电脑启动」展开后显示的命令和复制。 */
    usbCommand: String = "",
    onCopyUsbCommand: () -> Unit = {},
    onGrantShizuku: () -> Unit = {},
    onOpenShizukuGuide: () -> Unit = {},
    onOpenRoot: () -> Unit = {},
    /** 「自动跳过开屏广告」:你自己打开 App 时 Mika 经无障碍替你点跳过;为空时不显示。 */
    splashSkip: Boolean = true,
    onSplashSkip: ((Boolean) -> Unit)? = null,
    /** Mika 能读的文件夹(名字);为空时不显示这一行。 */
    folders: List<String>? = null,
    onOpenFolders: () -> Unit = {},
    /** 页尾「兼容性自检」:手机操作不好用时来这里跑一遍。 */
    onOpenSelfCheck: () -> Unit = {},
    /** 「应用访问」一行:禁用了几个 App(0 不写);为空时不显示。 */
    blockedApps: Int? = null,
    onOpenAppAccess: () -> Unit = {},
    /** 「熄屏和锁屏时」一组(自动解锁、电池、精确闹钟),排在连接方式下面;安卓 12 以下也显示,提醒照样要靠它按时响。 */
    screenOff: (@Composable () -> Unit)? = null,
    scrollState: ScrollState = rememberScrollState(),
) {
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { onRefreshShizuku() }
    val check = Prerequisites.check(status, hasMainModel = true)
    PageScaffold(stringResource(R.string.settings_phone_ops), onBack, scrollState = scrollState) {
        val modern = status.sdkInt >= Prerequisites.MIN_SDK
        PhoneOpsStatusCard(status, check.problems, onProblem)
        // 安卓 12 以下手机操作不可用(状态卡已说明),不列连接方式、应用访问和开屏广告
        if (modern) {
            GroupLabel(stringResource(R.string.phone_connection))
            ConnectionRows(status, rootPresent, usbCommand, onCopyUsbCommand, onRepair, onGrantShizuku, onOpenShizukuGuide, onOpenRoot)
        }
        screenOff?.invoke()
        if (modern) {
            if (blockedApps != null || onSplashSkip != null) {
                GroupLabel(stringResource(R.string.phone_ops_group_during))
                GroupCard {
                    // 能碰哪些 App 是手机操作的一部分:放在平时一组最上面
                    blockedApps?.let { n ->
                        ListRow(MikaIcons.Apps, stringResource(R.string.appaccess_title), first = true, onClick = onOpenAppAccess, modifier = Modifier.testTag("phone-app-access")) {
                            if (n > 0) RowValue(stringResource(R.string.appaccess_blocked_count, n))
                            RowChevron()
                        }
                    }
                    onSplashSkip?.let { change ->
                        val label = stringResource(R.string.settings_splash_skip)
                        ListRow(
                            MikaIcons.TouchControl, label, stringResource(R.string.settings_splash_skip_sub), first = blockedApps == null,
                            onClick = { change(!splashSkip) },
                            modifier = Modifier.focusHighlightTarget(SettingsFocusKey.SPLASH_SKIP),
                        ) {
                            MikaSwitch(splashSkip, change, Modifier.semantics { contentDescription = label })
                        }
                    }
                }
            }
        }
        folders?.let { names ->
            GroupCard(Modifier.padding(top = 12.dp)) {
                ListRow(
                    MikaIcons.Folder, stringResource(R.string.device_dirs_entry),
                    names.joinToString(stringResource(R.string.phone_data_list_separator), limit = 3, truncated = "…")
                        .ifEmpty { null },
                    first = true,
                    onClick = onOpenFolders, modifier = Modifier.testTag("phone-folders"),
                ) { RowChevron() }
            }
        }
        if (modern) {
            GroupCard(Modifier.padding(top = 12.dp)) {
                ListRow(
                    MikaIcons.ListChecks, stringResource(R.string.selfcheck_title), first = true,
                    onClick = onOpenSelfCheck, modifier = Modifier.testTag("phone-self-check"),
                ) { RowChevron() }
            }
        }
    }
}

/** 连接方式一组:四条启动内置助手的路,右边写各自在这台手机上的状态;标题和状态已经说清的不再写副标题。 */
@Composable
private fun ConnectionRows(
    status: SystemStatus,
    rootPresent: Boolean,
    usbCommand: String,
    onCopyUsbCommand: () -> Unit,
    onRepair: () -> Unit,
    onGrantShizuku: () -> Unit,
    onOpenShizukuGuide: () -> Unit,
    onOpenRoot: () -> Unit,
) {
    var usbOpen by rememberSaveable { mutableStateOf(false) }
    val helper = status.builtinShell
    val paired = status.wirelessPaired ?: (helper != BuiltinShellStatus.NotPaired)
    val shizuku = status.shizuku
    val installed = shizuku.installed || shizuku.running
    GroupCard {
        // 点了就是重新配对:配对状态和重新配对是同一件事,不分两行
        ListRow(
            MikaIcons.Globe, stringResource(R.string.phone_transport_wireless), first = true, onClick = onRepair,
            modifier = Modifier.testTag("phone-wireless").focusHighlightTarget(SettingsFocusKey.WIRELESS),
        ) {
            RowValue(
                when {
                    helper == BuiltinShellStatus.WirelessDebuggingOff -> stringResource(R.string.phone_wireless_off)
                    paired -> stringResource(R.string.phone_wireless_paired)
                    else -> stringResource(R.string.phone_wireless_not_paired)
                },
                // 助手经别的路(USB、Shizuku、root)连着时,没配对无线调试不算问题
                if (paired || helper == BuiltinShellStatus.Running) ValueTone.Plain else ValueTone.Bad,
            )
            RowChevron()
        }
        ListRow(
            MikaIcons.Desktop, stringResource(R.string.phone_start_usb),
            onClick = { usbOpen = !usbOpen }, modifier = Modifier.testTag("helper-start-usb"),
        ) { RowChevron() }
        if (usbOpen) {
            Box(Modifier.padding(start = 12.dp, end = 12.dp, bottom = 12.dp)) {
                UsbStartCard(status.helperRestart, usbCommand, onCopyUsbCommand)
            }
        }
        // Shizuku 在跑却没就绪(多半是没授权),才算出了问题
        val bad = !shizuku.ready && shizuku.running
        ListRow(
            MikaIcons.Shield, stringResource(R.string.phone_shizuku_group),
            tone = if (shizuku.ready) TileTone.Ok else if (bad) TileTone.Bad else TileTone.Neutral,
            // 要授权就授权、装了就打开它、没装就看教程
            onClick = if (installed) onGrantShizuku else onOpenShizukuGuide,
            modifier = Modifier.testTag("phone-shizuku-status").focusHighlightTarget(SettingsFocusKey.SHIZUKU),
        ) {
            RowValue(
                stringResource(
                    when {
                        !installed -> R.string.phone_shizuku_not_installed
                        !shizuku.running -> R.string.phone_shizuku_not_running
                        !shizuku.permissionGranted -> R.string.phone_shizuku_perm_needed
                        else -> R.string.phone_shizuku_ready
                    }
                ),
                when {
                    shizuku.ready -> ValueTone.Ok
                    bad -> ValueTone.Bad
                    else -> ValueTone.Plain
                },
            )
            RowChevron()
        }
        // root 常驻:没有的手机也看得到有这条路
        ListRow(
            MikaIcons.Key, PhoneSetupCopy.ROOT_GROUP,
            onClick = if (rootPresent) onOpenRoot else null, modifier = Modifier.testTag("helper-start-root"),
        ) {
            if (rootPresent) {
                RowValue(PhoneSetupCopy.ROOT_AVAILABLE)
                RowChevron()
            } else {
                RowValue(stringResource(R.string.phone_root_none))
            }
        }
    }
}

/**
 * 手机操作页顶上的状态卡:先说挡住操作手机的问题(系统太旧、内置助手、无障碍),再说只是提醒的(切 App 可能抢焦点);
 * 都没有就写「可以操作这台手机」和经哪条路连着。说法和修复按钮与设置首页顶上同一套([StatusCopy.banner])。
 */
@Composable
private fun PhoneOpsStatusCard(status: SystemStatus, problems: List<Problem>, onProblem: (Problem) -> Unit) {
    val problem = problems.firstOrNull { it is Problem.SystemTooOld || it is Problem.PhoneHelper || it is Problem.Accessibility }
        ?: problems.firstOrNull { it == Problem.FocusMayLeak }
    if (problem == null) {
        val via = if (status.builtinShell == BuiltinShellStatus.Running) helperChannel(status) else null
        StateCard(
            MikaIcons.Check, stringResource(R.string.phone_ops_ready),
            via?.let { stringResource(R.string.phone_helper_via, it) }, TileTone.Ok, Modifier.testTag("phone-ops-status").focusHighlightTarget(SettingsFocusKey.ACCESSIBILITY),
        )
        return
    }
    val copy = StatusCopy.banner(problem)
    val calm = problem == Problem.FocusMayLeak ||
        (problem as? Problem.PhoneHelper)?.status == BuiltinShellStatus.Connecting
    StateCard(
        MikaIcons.Exclaim, copy.title, copy.detail, if (calm) TileTone.Neutral else TileTone.Bad,
        Modifier.testTag("phone-ops-status").focusHighlightTarget(SettingsFocusKey.ACCESSIBILITY),
    ) {
        MikaButton(copy.link, { onProblem(problem) }, kind = ButtonKind.Tonal, size = ButtonSize.Small)
    }
}

/** 内置助手此刻经哪条路连着(手机操作页状态卡用):Shizuku 就绪就走它,否则看它是怎么起的;说不准就不写。 */
@Composable
internal fun helperChannel(status: SystemStatus): String? = when {
    status.shizuku.ready -> stringResource(R.string.phone_transport_shizuku)
    status.helperRestart == HelperRestart.Wireless -> stringResource(R.string.phone_transport_wireless)
    status.helperRestart == HelperRestart.UsbCommand || status.helperRestart == HelperRestart.LocalPort -> stringResource(R.string.phone_via_usb)
    else -> null
}
