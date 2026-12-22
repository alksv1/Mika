package com.wangzan101.mika.core.cap.phone.skydive

import com.wangzan101.mika.core.model.HttpSupport
import com.wangzan101.mika.core.screen.uistate.ScreenPort
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.channels.ClosedReceiveChannelException
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/** 一次 Skydive 会话怎么结束的。 */
enum class SkydiveEnd {
    /** 模型发了 computer.stop:它认为做完了。 */
    Done,
    /** 到了时限还没做完。 */
    TimedOut,
    /** 服务端关了会话或连接断了。 */
    Closed,
    /** 服务端报错(额度、参数……),见 [SkydiveOutcome.error]。 */
    Failed,
    /** 403:这个账号的套餐用不了 Skydive。 */
    NotEligible,
    /** 没登录或登录失效。 */
    SignInNeeded,
}

data class SkydiveOutcome(
    val end: SkydiveEnd,
    /** 执行了的指令,按顺序的简写(「点 (512,880)」「打字 5 个字」……),最多留最近 [MAX_LOG] 条。 */
    val actions: List<String>,
    val executed: Int,
    val failed: Int,
    /** 服务端说的话(有文字的事件拼起来),没有为空。 */
    val said: String = "",
    /** 收到过的、没处理的事件类型(看服务端还发了什么)。 */
    val otherEvents: Set<String> = emptySet(),
    val error: String? = null,
    val sessionId: String? = null,
    val elapsedMs: Long = 0,
) {
    companion object { const val MAX_LOG = 40 }
}

/**
 * 跑一次 Skydive:在 [screen] 上开连接、握手、把 [goal] 交给它,收指令一条条执行并回执,直到它说做完、出错、断开或到 [maxMs]。
 * [onAction] 每执行一条报一次(给进度显示)。取消时连接一并关掉。
 */
class SkydiveSession(
    private val port: SkydivePort,
    private val screen: ScreenPort,
    private val model: String = SkydiveProtocol.DEFAULT_MODEL,
    private val now: () -> Long = System::currentTimeMillis,
    private val url: String = SkydiveProtocol.URL,
) {
    suspend fun run(goal: String, maxMs: Long, onAction: (String) -> Unit = {}): SkydiveOutcome {
        val started = now()
        val log = ArrayDeque<String>()
        var executed = 0
        var failed = 0
        val said = StringBuilder()
        val others = linkedSetOf<String>()
        fun outcome(end: SkydiveEnd, error: String? = null, id: String? = null) = SkydiveOutcome(
            end, log.toList(), executed, failed, said.toString().trim().take(MAX_SAID), others, error, id, now() - started,
        )

        val creds = try {
            port.credentials()
        } catch (e: SkydiveSignInNeeded) {
            return outcome(SkydiveEnd.SignInNeeded, e.message)
        }
        // 先读一次屏:手机屏还没建时建起来,也拿到屏幕大小
        val snap = screen.peek()
        port.open().use { link ->
            val ok = when (val h = skydiveHandshake(port, link, creds, model, url)) {
                null -> return outcome(SkydiveEnd.Failed, "bad_handshake_response")
                is Handshake.Refused -> return outcome(h.end, h.detail)
                is Handshake.Ok -> h
            }
            val sessionId = ok.sessionId
            link.accept(ok.answer)
            if (!link.awaitOpen(OPEN_TIMEOUT_MS)) return outcome(SkydiveEnd.Closed, "data_channel_not_open", sessionId)
            val driver = SkydiveDriver(screen, link.videoWidth, link.videoHeight, snap.width.coerceAtLeast(1), snap.height.coerceAtLeast(1))
            // 先说明这是手机(和实时操控页同一条说明),再交代要做的事
            link.send(SkydiveProtocol.textAppend(SkydiveProtocol.PHONE_PRIMER + "\n\n" + goal))
            val deadline = started + maxMs
            while (true) {
                val left = deadline - now()
                if (left <= 0) return outcome(SkydiveEnd.TimedOut, id = sessionId)
                val text = try {
                    withTimeoutOrNull(left) { link.messages.receive() } ?: return outcome(SkydiveEnd.TimedOut, id = sessionId)
                } catch (e: ClosedReceiveChannelException) {
                    return outcome(SkydiveEnd.Closed, "connection_closed", sessionId)
                }
                when (val ev = SkydiveProtocol.parse(text)) {
                    is ServerEvent.Commands -> {
                        var stop = false
                        val results = ev.commands.map { p ->
                            if (p.command == Command.Stop) stop = true
                            val code = try {
                                driver.execute(p.command, now)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                "error_${e.javaClass.simpleName}".take(60)
                            }
                            if (code == null) executed++ else failed++
                            describe(p.command, driver, code)?.let { line ->
                                log.addLast(line)
                                while (log.size > SkydiveOutcome.MAX_LOG) log.removeFirst()
                                onAction(line)
                            }
                            CommandResult(p.id, code == null, now(), code)
                        }
                        if (results.isNotEmpty()) link.send(SkydiveProtocol.results(results))
                        if (stop) return outcome(SkydiveEnd.Done, id = sessionId)
                    }
                    is ServerEvent.Error -> {
                        val detail = listOfNotNull(ev.code, ev.message).joinToString(": ").take(300)
                        if (ev.code == "rate_limit_exceeded" || ev.code == "usage_limit_reached" || ev.code == "insufficient_quota") {
                            return outcome(SkydiveEnd.Failed, detail, sessionId)
                        }
                        others += "error:${ev.code}"
                    }
                    ServerEvent.Closed -> return outcome(SkydiveEnd.Closed, "server_closed", sessionId)
                    is ServerEvent.Other -> {
                        if (ev.type.isNotEmpty()) others += ev.type
                        skydiveSpokenText(ev.raw)?.let { said.append(it) }
                    }
                    ServerEvent.SessionCreated, ServerEvent.InputAccepted, is ServerEvent.Safety -> Unit
                }
            }
        }
    }

    private fun describe(c: Command, d: SkydiveDriver, failure: String?): String? {
        val (x, y) = d.toScreen(d.cursorX, d.cursorY)
        val line = when (c) {
            is Command.Click -> "tap ($x,$y)"
            is Command.Release -> "swipe to ($x,$y)"
            is Command.Scroll -> "scroll at ($x,$y) by (${c.dx?.value?.toInt() ?: 0},${c.dy?.value?.toInt() ?: 0})"
            is Command.Text -> "type ${c.text.length} chars"
            is Command.Press -> "key ${c.key}"
            is Command.Key -> "key ${c.name}"
            is Command.LongPress -> "long press ($x,$y)"
            is Command.Unknown -> "unknown ${c.type}"
            Command.Stop -> "stop"
            else -> return null
        }
        return if (failure == null) line else "$line failed: $failure"
    }

    companion object {
        const val OPEN_TIMEOUT_MS = 15_000L
        const val MAX_SAID = 2000
    }
}
