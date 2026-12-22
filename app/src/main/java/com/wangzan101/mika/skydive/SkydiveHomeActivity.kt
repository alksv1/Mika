package com.wangzan101.mika.skydive

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.addCallback
import androidx.activity.compose.setContent
import androidx.compose.runtime.mutableIntStateOf
import com.wangzan101.mika.cap.phone.skydive.SkydiveRecents
import com.wangzan101.mika.cap.phone.skydive.SkydiveStage
import com.wangzan101.mika.skydive.ui.SkydiveHome
import com.wangzan101.mika.skydive.ui.launchableApps
import com.wangzan101.mika.ui.theme.MikaTheme

/**
 * 实时操控页那块虚拟屏上的「桌面」:顶上一个搜索框、一行最近用过,下面是手机上能打开的全部 App;点哪个就在这块屏上打开哪个。
 * 只由内置助手放到 Mika 的虚拟屏上(exported 是为了让 shell 身份的 am start 能启动它),不出现在最近任务里。
 * 带 [SkydiveStage.EXTRA_SEARCH] 打开时(Skydive 按了 Cmd+空格)直接把光标放进搜索框。
 */
class SkydiveHomeActivity : ComponentActivity() {
    /** 每次要求进搜索加一,界面据此重新聚焦搜索框。 */
    private val searchRequests = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 桌面页是这块屏的底:返回键不把它关掉,不然屏上什么都没有,Skydive 还以为停在桌面
        onBackPressedDispatcher.addCallback(this) {}
        noteSearch(intent)
        val apps = launchableApps(this)
        val recents = SkydiveRecents.list(this)
        setContent {
            MikaTheme(dark = false) {
                SkydiveHome(apps, recents, searchRequests.intValue) { pkg ->
                    val stage = SkydiveStage.current
                    if (stage == null || !stage.openAppNow(pkg)) {
                        packageManager.getLaunchIntentForPackage(pkg)?.let { startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        noteSearch(intent)
    }

    private fun noteSearch(intent: Intent?) {
        if (intent?.getBooleanExtra(SkydiveStage.EXTRA_SEARCH, false) == true) searchRequests.intValue++
    }
}
