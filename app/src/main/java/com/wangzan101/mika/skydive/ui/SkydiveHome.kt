package com.wangzan101.mika.skydive.ui

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import com.wangzan101.mika.ui.theme.MikaIcons

/** 桌面上的一个 App;[english] 是它的英文名(和 [label] 一样时为 null)。 */
class HomeApp(val packageName: String, val label: String, val icon: Bitmap, val english: String? = null) {
    /**
     * 搜索词对不对得上:中文名、英文名、包名任一包含它都算;搜索词里夹着英文名或中文名(比如 Skydive 先打了 WeChat 又补了半个「微」)也算。
     */
    fun matches(query: String): Boolean = homeAppMatches(label, english, packageName, query)
}

/** [HomeApp.matches] 的规则,单独拿出来好测。 */
internal fun homeAppMatches(label: String, english: String?, packageName: String, query: String): Boolean {
    val q = query.trim()
    if (q.isEmpty()) return true
    val names = listOfNotNull(label, english).map { it.trim() }.filter { it.isNotEmpty() }
    return names.any { it.contains(q, ignoreCase = true) || (it.length >= 2 && q.contains(it, ignoreCase = true)) } ||
        packageName.contains(q, ignoreCase = true) ||
        q.split(' ', '\u3000').filter { it.length >= 2 }.any { w -> names.any { it.contains(w, ignoreCase = true) } }
}

/** 按英文语言读这个 App 的名字资源(模型常按英文名找 App);和 [label] 一样或读不到为 null。 */
internal fun englishLabel(pm: android.content.pm.PackageManager, ri: android.content.pm.ResolveInfo, en: android.content.res.Configuration, label: String): String? =
    runCatching {
        val res = ri.activityInfo.labelRes.takeIf { it != 0 } ?: ri.activityInfo.applicationInfo.labelRes
        if (res == 0) null else pm.getResourcesForApplication(ri.activityInfo.applicationInfo).let { r ->
            android.content.res.Resources(r.assets, r.displayMetrics, en).getString(res)
        }
    }.getOrNull()?.takeIf { it.isNotBlank() && it != label }

/** 手机上能从桌面打开的 App(去掉 Mika 自己),按名字排。 */
fun launchableApps(context: Context): List<HomeApp> {
    val pm = context.packageManager
    val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
    val en = android.content.res.Configuration(context.resources.configuration).apply { setLocale(java.util.Locale.ENGLISH) }
    return pm.queryIntentActivities(intent, 0)
        .filter { it.activityInfo.packageName != context.packageName }
        .distinctBy { it.activityInfo.packageName }
        .map { ri ->
            val label = ri.loadLabel(pm).toString()
            HomeApp(ri.activityInfo.packageName, label, ri.loadIcon(pm).toBitmap(144, 144), englishLabel(pm, ri, en, label))
        }
        .sortedBy { it.label }
}

private val Ink = Color(0xFF1C1C1E)
private val Grey = Color(0xFF8E8E93)

/**
 * 虚拟屏上的桌面,给 Skydive 用:最上面一个搜索框(点了能直接打字,结果当场筛出来),一行「最近用过」,
 * 下面三列全部 App。Skydive 看到的画面不大,所以图标和名字都放大、每格整块都能点,稍微偏一点也点得中。
 * 常用的不用滑就看得到,别的搜一下就有。[searchRequests] 变了就把光标放进搜索框。
 */
@Composable
fun SkydiveHome(apps: List<HomeApp>, recents: List<String>, searchRequests: Int, onOpen: (String) -> Unit) {
    var query by remember { mutableStateOf("") }
    val focus = remember { FocusRequester() }
    LaunchedEffect(searchRequests) { if (searchRequests > 0) { query = ""; runCatching { focus.requestFocus() } } }
    val q = query.trim()
    val shown = if (q.isEmpty()) apps else apps.filter { it.matches(q) }
    val recent = if (q.isEmpty()) recents.mapNotNull { p -> apps.firstOrNull { it.packageName == p } } else emptyList()
    LazyVerticalGrid(
        columns = GridCells.Fixed(3),
        modifier = Modifier.fillMaxSize().background(Color(0xFFEDEEF1)),
        contentPadding = PaddingValues(start = 10.dp, end = 10.dp, top = 40.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        item(span = { GridItemSpan(3) }) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 6.dp).height(54.dp).clip(RoundedCornerShape(27.dp)).background(Color.White)
                    .clickable { runCatching { focus.requestFocus() } }.padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(MikaIcons.Search, null, Modifier.size(20.dp), tint = Grey)
                Spacer(Modifier.width(10.dp))
                Box(Modifier.weight(1f)) {
                    if (query.isEmpty()) Text("搜索 App / Search apps", fontSize = 18.sp, color = Grey, maxLines = 1)
                    BasicTextField(query, { query = it }, Modifier.fillMaxWidth().focusRequester(focus), singleLine = true,
                        textStyle = TextStyle(fontSize = 18.sp, color = Ink), cursorBrush = SolidColor(Ink))
                }
            }
        }
        if (recent.isNotEmpty()) {
            item(span = { GridItemSpan(3) }) { Label("最近用过 · Recent") }
            items(recent, key = { "r:" + it.packageName }) { AppCell(it, onOpen) }
            item(span = { GridItemSpan(3) }) { Label("全部 App · All apps") }
        }
        items(shown, key = { it.packageName }) { AppCell(it, onOpen) }
    }
}

@Composable
private fun Label(text: String) {
    Text(text, fontSize = 15.sp, color = Grey, modifier = Modifier.padding(start = 8.dp, top = 6.dp))
}

@Composable
private fun AppCell(app: HomeApp, onOpen: (String) -> Unit) {
    // 整格都能点(不只图标和字),格子之间不留点了没反应的空白
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable { onOpen(app.packageName) }.padding(vertical = 10.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Image(app.icon.asImageBitmap(), app.label, Modifier.size(64.dp))
        Spacer(Modifier.height(8.dp))
        Text(app.label, fontSize = 15.sp, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
    }
}
