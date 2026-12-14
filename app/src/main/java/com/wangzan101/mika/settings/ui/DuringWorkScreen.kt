package com.wangzan101.mika.settings.ui

import com.wangzan101.mika.core.model.usage.TokenBudgetLimits
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.wangzan101.mika.R
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import com.wangzan101.mika.ui.components.MikaSwitch
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import com.wangzan101.mika.ui.components.GroupCard
import com.wangzan101.mika.ui.components.GroupLabel
import com.wangzan101.mika.ui.components.ListRow
import com.wangzan101.mika.ui.components.PageScaffold
import com.wangzan101.mika.ui.components.RadioRow
import com.wangzan101.mika.ui.components.RowChevron
import com.wangzan101.mika.ui.components.RowValue
import com.wangzan101.mika.ui.components.focusHighlightTarget
import com.wangzan101.mika.ui.theme.MikaIcons
import com.wangzan101.mika.core.cap.phone.OperatingPace

/**
 * 设置 › 任务运行,一页:只放要用户拿主意的——自主模式(默认关)、口袋模式(进口袋黑屏防误触、做完自动锁屏,一个开关)、
 * 操作节奏(快 / 标准 / 像人,
 * 按应用设置)、费用(每个任务的 Token 预算、显示任务费用)。亮屏、静音、动画、并行、步数和时长这些上限由 Mika 定,不放出来。
 * [scrollState] 由切页的一方给进来,从子页回来才停在原来的位置。
 */
@Composable
fun DuringWorkScreen(
    onBack: () -> Unit,
    pocket: Boolean = false, onPocket: (Boolean) -> Unit = {},
    autonomous: Boolean = false, onAutonomous: (Boolean) -> Unit = {},
    operatingPace: OperatingPace = OperatingPace.DEFAULT, onOperatingPace: (OperatingPace) -> Unit = {},
    onOpenAppPace: () -> Unit = {},
    tokenBudget: Long? = null, onTokenBudget: (Long?) -> Unit = {},
    showTaskCost: Boolean = false, onShowTaskCost: (Boolean) -> Unit = {},
    scrollState: ScrollState = rememberScrollState(),
) {
    val context = LocalContext.current
    var editingTokenBudget by remember { mutableStateOf(false) }
    var customTokenBudget by remember { mutableStateOf("") }
    PageScaffold(stringResource(R.string.settings_during_work), onBack, scrollState = scrollState) {
        GroupLabel(AutonomyCopy.GROUP)
        GroupCard {
            ListRow(
                MikaIcons.Route, AutonomyCopy.TITLE, AutonomyCopy.SUBTITLE, first = true,
                onClick = { onAutonomous(!autonomous) },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.AUTONOMOUS),
            ) {
                MikaSwitch(autonomous, onAutonomous, Modifier.testTag("work-autonomous"))
            }
        }
        // 口袋模式:防误触和做完锁屏都靠距离、光线传感器,一个开关管两件事
        GroupLabel(stringResource(R.string.settings_work_group_pocket))
        GroupCard {
            val pocketAvailable = remember { com.wangzan101.mika.pocket.PocketGuardManager.sensorsAvailable(context) }
            ListRow(
                MikaIcons.Shield, stringResource(R.string.pocket_mode_title),
                stringResource(if (pocketAvailable) R.string.pocket_mode_summary else R.string.pocket_guard_unavailable),
                first = true,
                onClick = { if (pocketAvailable || pocket) onPocket(!pocket) },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.POCKET_GUARD),
            ) {
                MikaSwitch(pocket, onPocket, Modifier.testTag("work-pocket-guard"), enabled = pocketAvailable || pocket)
            }
        }
        GroupLabel(stringResource(R.string.settings_pace))
        GroupCard {
            Column(Modifier.fillMaxWidth().focusHighlightTarget(SettingsFocusKey.OPERATING_PACE)) {
                OperatingPace.entries.forEachIndexed { i, p ->
                    RadioRow(paceLabel(p), selected = p == operatingPace, onClick = { onOperatingPace(p) }, subtitle = paceDetail(p), first = i == 0)
                }
            }
            // 按应用覆盖:单个 App 单独设快慢,没设的跟着上面选的全局档
            ListRow(
                null, stringResource(R.string.settings_pace_per_app), stringResource(R.string.settings_pace_per_app_sub),
                onClick = onOpenAppPace, modifier = Modifier.testTag("work-app-pace"),
            ) { RowChevron() }
        }
        GroupLabel(stringResource(R.string.timeline_cost))
        GroupCard {
            ListRow(
                MikaIcons.Chart, stringResource(R.string.settings_task_token_budget), first = true,
                onClick = {
                    customTokenBudget = tokenBudget?.takeIf { it !in TokenBudgetLimits.PRESETS }?.toString().orEmpty()
                    editingTokenBudget = true
                },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.TOKEN_BUDGET).testTag("work-token-budget"),
            ) {
                RowValue(tokenBudget?.let(::tokenBudgetNumber) ?: stringResource(R.string.settings_token_budget_unlimited))
                RowChevron()
            }
            ListRow(
                MikaIcons.Eye, stringResource(R.string.settings_show_task_cost),
                onClick = { onShowTaskCost(!showTaskCost) },
                modifier = Modifier.focusHighlightTarget(SettingsFocusKey.SHOW_TASK_COST),
            ) {
                MikaSwitch(showTaskCost, onShowTaskCost, Modifier.testTag("work-show-task-cost"))
            }
        }
    }
    if (editingTokenBudget) TokenBudgetDialog(
        title = stringResource(R.string.settings_task_token_budget),
        description = stringResource(R.string.settings_task_token_budget_sub),
        current = tokenBudget,
        custom = customTokenBudget,
        onCustom = { customTokenBudget = it.filter(Char::isDigit).take(9) },
        onPick = { onTokenBudget(it); editingTokenBudget = false },
        onDismiss = { editingTokenBudget = false },
    )
}

@Composable
private fun paceLabel(p: OperatingPace): String = stringResource(
    when (p) {
        OperatingPace.FAST -> R.string.settings_pace_fast
        OperatingPace.STANDARD -> R.string.settings_pace_standard
        OperatingPace.HUMAN -> R.string.settings_pace_human
    },
)

@Composable
private fun paceDetail(p: OperatingPace): String = stringResource(
    when (p) {
        OperatingPace.FAST -> R.string.settings_pace_fast_detail
        OperatingPace.STANDARD -> R.string.settings_pace_standard_detail
        OperatingPace.HUMAN -> R.string.settings_pace_human_detail
    },
)

// ---------- 悬浮胶囊 ----------
