package com.wangzan101.mika.core.cap.phone.skydive

import com.wangzan101.mika.core.screen.uistate.ActionResult
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * 把 Skydive 的桌面指令换成手机屏上的触摸(经 [ScreenPort],和 Mika 自己点屏走同一条路)。
 *
 * 模型看到的是我们发过去的视频画面([videoW]×[videoH]),坐标都按画面像素给;屏幕是 [screenW]×[screenH],按比例换算。
 * 鼠标语义换成触屏:
 * - move 只挪光标;click = 在光标处点一下(带坐标时先挪过去);
 * - drag 按下、之后的 move 记路径、release 抬起 = 一笔滑动;从屏幕边上开始的拖动照样是一笔滑动,系统手势导航自己会认;
 * - scroll(dx, dy):手指从光标处往反方向划 (dx, dy),dy 为正是往下看(手指往上划);
 * - text 打进当前输入框;press 按键(回车、退格、返回……),单个字符当文字打;
 * - sleep 等一会儿,wait 什么都不做,stop 由会话处理。
 */
class SkydiveDriver(
    private val screen: ScreenPort,
    private val videoW: Int,
    private val videoH: Int,
    private val screenW: Int,
    private val screenH: Int,
) {
    val videoWidth: Int get() = videoW
    val videoHeight: Int get() = videoH

    /** 光标,画面像素。 */
    var cursorX = videoW / 2.0
        private set
    var cursorY = videoH / 2.0
        private set
    private var drag: MutableList<Pair<Double, Double>>? = null
    private var dragStartedAt = 0L

    /** 执行一条;成功为 null,失败给出回执里的错误代码。 */
    suspend fun execute(c: Command, now: () -> Long = System::currentTimeMillis): String? = when (c) {
        is Command.Move -> {
            moveTo(c.x, c.y)
            drag?.add(cursorX to cursorY)
            null
        }
        is Command.Click -> {
            moveTo(c.x, c.y)
            val (x, y) = toScreen(cursorX, cursorY)
            var r: ActionResult = screen.tapXY(x, y)
            if (c.count >= 2 && r.isOk) r = screen.tapXY(x, y)
            r.code()
        }
        is Command.Drag -> {
            moveTo(c.x, c.y)
            drag = mutableListOf(cursorX to cursorY)
            dragStartedAt = now()
            null
        }
        Command.Release -> {
            val path = drag
            drag = null
            if (path == null) null else {
                val end = cursorX to cursorY
                if (path.last() != end) path += end
                stroke(path, (now() - dragStartedAt).coerceIn(MIN_STROKE_MS, MAX_STROKE_MS))
            }
        }
        is Command.Scroll -> {
            moveTo(c.x, c.y)
            val dx = c.dx?.value ?: 0.0
            val dy = c.dy?.value ?: 0.0
            if (dx == 0.0 && dy == 0.0) null else {
                val endX = (cursorX - dx).coerceIn(0.0, videoW - 1.0)
                val endY = (cursorY - dy).coerceIn(0.0, videoH - 1.0)
                stroke(listOf(cursorX to cursorY, endX to endY), SCROLL_MS)
            }
        }
        is Command.Sleep -> {
            delay(c.ms.coerceIn(0, MAX_SLEEP_MS))
            null
        }
        is Command.Text -> if (c.text.isEmpty()) null else screen.typeText(null, null, c.text).code()
        is Command.Press -> press(c.key)
        is Command.Key -> press(c.name)
        is Command.LongPress -> {
            moveTo(c.x, c.y)
            val (x, y) = toScreen(cursorX, cursorY)
            screen.longPressXY(x, y, (c.ms ?: LONG_PRESS_MS).coerceIn(300, 3000)).code()
        }
        Command.Wait, Command.Stop -> null
        is Command.Unknown -> "unsupported_command"
    }

    private suspend fun press(raw: String): String? {
        val lower = raw.lowercase().replace(" ", "")
        // Cmd+空格 在 Mac 上是 Spotlight:这里是「搜 App」(屏幕那边接成打开桌面页的搜索)
        if (lower.endsWith("+space") && listOf("cmd", "command", "meta", "super", "ctrl").any { lower.startsWith("$it+") }) {
            return screen.pressKey(KEYCODE_SEARCH).code()
        }
        // 别的组合键(cmd+a 之类)手机上没有,只认最后一个键
        val key = raw.substringAfterLast('+').trim()
        val norm = key.lowercase().replace("_", "").replace("-", "")
        val code = KEYS[norm]
        return when {
            norm == "back" || norm == "escape" || norm == "esc" -> screen.back().code()
            code != null -> screen.pressKey(code).code()
            key.length == 1 -> screen.typeText(null, null, key).code()
            else -> "unsupported_key"
        }
    }

    /**
     * 一笔滑动。电脑上滚轮、拖动都没有惯性,滚多少走多少;手机上松手时手指还带着速度,列表会顺着惯性再甩出去一大段。
     * 所以:按距离定时长(不再固定很短),越到终点越慢,到了终点再停一会儿才抬手,抬手时速度为零,停在哪就是哪。
     */
    private suspend fun stroke(path: List<Pair<Double, Double>>, durationMs: Long): String? {
        val pts = path.map { (x, y) -> toScreen(x, y) }
        if (pts.size < 2 || pts.distinct().size == 1) {
            val (x, y) = pts.first()
            return screen.tapXY(x, y).code()
        }
        val planned = settledStroke(pts, durationMs)
        val r = screen.gesture(listOf(planned.first), planned.second)
        if (r.isOk) return null
        return screen.swipe(pts.first().first, pts.first().second, pts.last().first, pts.last().second, planned.second).code()
    }

    private fun moveTo(x: Coord?, y: Coord?) {
        x?.let { cursorX = (if (it.relative) cursorX + it.value else it.value).coerceIn(0.0, videoW - 1.0) }
        y?.let { cursorY = (if (it.relative) cursorY + it.value else it.value).coerceIn(0.0, videoH - 1.0) }
    }

    fun toScreen(vx: Double, vy: Double): Pair<Int, Int> {
        val x = (vx * screenW / videoW).roundToInt().coerceIn(0, screenW - 1)
        val y = (vy * screenH / videoH).roundToInt().coerceIn(0, screenH - 1)
        return x to y
    }

    private val ActionResult.isOk: Boolean get() = this !is ActionResult.Failed

    private fun ActionResult.code(): String? = (this as? ActionResult.Failed)?.reason?.take(60)

    companion object {
        const val SCROLL_MS = 300L
        /** 手机的搜索键:这里表示「找 App」。 */
        const val KEYCODE_SEARCH = 84
        /** 滑动速度上限(像素 / 毫秒):再快松手前就刹不住。 */
        const val STROKE_PX_PER_MS = 1.6
        const val MAX_MOVE_MS = 1200L
        /** 到终点后停多久再抬手。 */
        const val HOLD_MS = 120L
        private const val MOVE_POINTS = 16

        /**
         * 把一条折线排成等时间间隔的点:前 [MOVE_POINTS] 个点沿路径走完(先快后慢),后面若干个点停在终点([HOLD_MS]),
         * 一共不超过 32 个点。返回(点, 总时长)。按点均匀排时刻的注入方式下,停在终点的那几个点就是「停一会儿再抬手」。
         */
        fun settledStroke(pts: List<Pair<Int, Int>>, requestedMs: Long): Pair<List<Pair<Int, Int>>, Long> {
            val seg = pts.zipWithNext { a, b -> kotlin.math.hypot((b.first - a.first).toDouble(), (b.second - a.second).toDouble()) }
            val total = seg.sum()
            val moveMs = maxOf(requestedMs, (total / STROKE_PX_PER_MS).toLong()).coerceIn(250L, MAX_MOVE_MS)
            fun at(d: Double): Pair<Int, Int> {
                var left = d
                for (i in seg.indices) {
                    if (left <= seg[i] || i == seg.lastIndex) {
                        val t = if (seg[i] == 0.0) 1.0 else (left / seg[i]).coerceIn(0.0, 1.0)
                        val a = pts[i]; val b = pts[i + 1]
                        return (a.first + (b.first - a.first) * t).roundToInt() to (a.second + (b.second - a.second) * t).roundToInt()
                    }
                    left -= seg[i]
                }
                return pts.last()
            }
            val move = (0 until MOVE_POINTS).map { i ->
                val t = i / (MOVE_POINTS - 1.0)
                at(total * (1 - (1 - t) * (1 - t)))
            }
            val dt = moveMs.toDouble() / (MOVE_POINTS - 1)
            val holdPoints = kotlin.math.ceil(HOLD_MS / dt).toInt().coerceIn(2, 32 - MOVE_POINTS)
            val all = move + List(holdPoints) { pts.last() }
            return all to (dt * (all.size - 1)).toLong()
        }
        const val MIN_STROKE_MS = 120L
        const val MAX_STROKE_MS = 2000L
        const val MAX_SLEEP_MS = 10_000L
        const val LONG_PRESS_MS = 800L

        /** 按键名 → 安卓 KeyEvent 键码。 */
        private val KEYS = mapOf(
            "enter" to 66, "return" to 66, "backspace" to 67, "delete" to 67, "del" to 67,
            "home" to 3, "tab" to 61, "space" to 62, "spacebar" to 62,
            "up" to 19, "arrowup" to 19, "down" to 20, "arrowdown" to 20,
            "left" to 21, "arrowleft" to 21, "right" to 22, "arrowright" to 22,
            "pageup" to 92, "pagedown" to 93,
        )
    }
}
