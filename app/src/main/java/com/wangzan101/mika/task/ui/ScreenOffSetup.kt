package com.wangzan101.mika.task.ui

import com.wangzan101.mika.ui.components.LocalFocusTarget
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.wangzan101.mika.R
import com.wangzan101.mika.device.CredentialUnlock
import com.wangzan101.mika.device.ui.DeviceAccessSection
import com.wangzan101.mika.i18n.tr
import com.wangzan101.mika.i18n.trPlural
import com.wangzan101.mika.settings.DeviceAccessSettings
import com.wangzan101.mika.settings.ui.SettingsFocusKey
import com.wangzan101.mika.task.TriggerRuntime
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.ValueTone
import com.wangzan101.mika.ui.components.focusHighlightTarget
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.ui.theme.MikaTheme

/**
 * 设置 › 手机操作里的「熄屏和锁屏时」一组:锁屏时自动解锁(开关和锁屏凭据合一行,见 [DeviceAccessSection])、电池用量、精确闹钟。
 * 管的是熄屏、锁屏时 Mika 还能不能干活,所有任务共用,不只定时任务。电池和闹钟只读状态、跳到系统标准设置页;
 * 它们只在要处理时出现(电池受限、闹钟没开),或从搜索找它们进来时亮出来。
 * 定时任务页只在有要处理的项时放一行 [ScreenOffSummaryRow],点了跳到这里。
 */
@Composable
internal fun ScreenOffGroup(settings: DeviceAccessSettings) {
    val context = LocalContext.current
    val readiness = rememberScreenOffReadiness(settings)
    var openFailed by remember { mutableStateOf(false) }
    fun open(vararg intents: Intent) {
        openFailed = !openFirst(context, *intents)
    }
    val appDetails = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null))
    val focusId = LocalFocusTarget.current?.current?.id
    val showBattery = remember { focusId == SettingsFocusKey.SCREEN_OFF_BATTERY } || readiness.battery == PlanBatteryPolicy.Restricted
    val showAlarm = remember { focusId == SettingsFocusKey.SCREEN_OFF_ALARM } || !readiness.exactAlarm

    GroupLabel(tr(R.string.plans_screen_off_title))
    GroupCard(
        note = tr(if (openFailed) R.string.plans_screen_off_open_failed else R.string.plans_screen_off_foot),
        noteColor = if (openFailed) MikaTheme.colors.bad else Color.Unspecified,
    ) {
        DeviceAccessSection(settings, localTasks = true)
        if (showBattery) ListRow(
            MikaIcons.Leaf, tr(R.string.plans_screen_off_battery),
            subtitle = if (readiness.battery == PlanBatteryPolicy.Restricted) tr(R.string.plans_screen_off_battery_restricted_sub) else null,
            // 受限要在应用详情的电池页里改;其余去系统标准的「电池优化」列表
            onClick = {
                if (readiness.battery == PlanBatteryPolicy.Restricted) open(appDetails)
                else open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS), appDetails)
            },
            modifier = Modifier.testTag("plan-screen-off-battery").focusHighlightTarget(SettingsFocusKey.SCREEN_OFF_BATTERY),
        ) {
            when (readiness.battery) {
                PlanBatteryPolicy.Restricted -> RowValue(tr(R.string.plans_screen_off_battery_restricted), ValueTone.Bad)
                PlanBatteryPolicy.Managed -> RowValue(tr(R.string.plans_screen_off_battery_optimized))
                PlanBatteryPolicy.Unrestricted -> RowValue(tr(R.string.plans_screen_off_battery_unrestricted), ValueTone.Ok)
                PlanBatteryPolicy.Unknown -> Unit
            }
            RowChevron()
        }
        if (showAlarm) ListRow(
            MikaIcons.Alarm, tr(R.string.plans_screen_off_alarm),
            onClick = { open(TriggerRuntime.exactAlarmSettings(context), appDetails) },
            modifier = Modifier.testTag("plan-screen-off-alarm").focusHighlightTarget(SettingsFocusKey.SCREEN_OFF_ALARM),
        ) {
            RowValue(tr(if (readiness.exactAlarm) R.string.state_on else R.string.state_off),
                if (readiness.exactAlarm) ValueTone.Ok else ValueTone.Warn)
            RowChevron()
        }
    }
}

/** 读三项条件;从系统设置回来时重读,刚改的权限、电池策略、锁屏方式要立刻反映出来。 */
@Composable
private fun rememberScreenOffReadiness(settings: DeviceAccessSettings): ScreenOffReadiness {
    val context = LocalContext.current
    val config by settings.config.collectAsState()
    var resumes by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        resumes++
        onPauseOrDispose {}
    }
    val system = remember(resumes) { readSystem(context) }
    return ScreenOffReadiness(system.exactAlarm, system.battery, unlockReadiness(config, system.deviceSecure, CredentialUnlock.supported()))
}

/** 定时任务页底下的一行:熄屏时有几项要处理;都好了就不显示。点它跳到手机操作的 [ScreenOffGroup]。 */
@Composable
internal fun ScreenOffSummaryRow(settings: DeviceAccessSettings, onClick: () -> Unit) {
    val pending = rememberScreenOffReadiness(settings).pending
    if (pending == 0) return
    GroupCard(Modifier.padding(top = 12.dp)) {
        ListRow(MikaIcons.Alarm, tr(R.string.plans_screen_off_row), first = true, onClick = onClick, modifier = Modifier.testTag("plan-screen-off")) {
            RowValue(trPlural(R.plurals.plans_screen_off_pending, pending), ValueTone.Warn)
            RowChevron()
        }
    }
}

private data class SystemState(val exactAlarm: Boolean, val battery: PlanBatteryPolicy, val deviceSecure: Boolean)

private fun readSystem(context: Context): SystemState {
    val battery = runCatching {
        val activity = context.getSystemService(ActivityManager::class.java)
        val power = context.getSystemService(PowerManager::class.java)
        when {
            activity?.isBackgroundRestricted == true -> PlanBatteryPolicy.Restricted
            power == null -> PlanBatteryPolicy.Unknown
            power.isIgnoringBatteryOptimizations(context.packageName) -> PlanBatteryPolicy.Unrestricted
            else -> PlanBatteryPolicy.Managed
        }
    }.getOrDefault(PlanBatteryPolicy.Unknown)
    // 读不到就当设了锁屏密码:宁可多提示一句去存凭据,也不误报「已就绪」
    val secure = runCatching { context.getSystemService(KeyguardManager::class.java)?.isDeviceSecure }.getOrNull() ?: true
    return SystemState(TriggerRuntime.canScheduleExactly(context), battery, secure)
}

/** 依次尝试系统标准设置页,打开一个就停;都打不开返回 false。 */
private fun openFirst(context: Context, vararg intents: Intent): Boolean {
    for (intent in intents) {
        try {
            context.startActivity(intent)
            return true
        } catch (_: ActivityNotFoundException) {
            // 这个机型没有这一页,试下一页
        } catch (_: SecurityException) {
            // 个别系统不让第三方打开这一页,试下一页
        }
    }
    return false
}
