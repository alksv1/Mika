package com.wangzan101.mika.core.cap.phone.skydive

import com.wangzan101.mika.core.tool.FakeScreen
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first

class SkydiveTest {
    private fun cmds(vararg c: String) =
        """{"type":"computer.commands","batch_seq":1,"updates":[${c.mapIndexed { i, s -> """{"op":"ready","command_id":"c$i","command":$s}""" }.joinToString(",")}]}"""

    @Test fun parsesReadyCommandsAndSkipsPreviews() {
        val ev = SkydiveProtocol.parse("""{"type":"computer.commands","updates":[
            {"op":"delta","command_id":"p","command":{"type":"computer.text","text":"x"}},
            {"op":"ready","command_id":"a","command":{"type":"computer.move","x":{"absolute":10},"y":{"relative":-5}}},
            {"command_id":"b","command":{"type":"computer.key","name":"enter"}}]}""") as ServerEvent.Commands
        assertEquals(listOf("a", "b"), ev.commands.map { it.id })
        assertEquals(Command.Move(Coord(10.0, false), Coord(-5.0, true)), ev.commands[0].command)
        assertEquals(Command.Press("enter"), ev.commands[1].command)
    }

    @Test fun resultsUseFloatTimestampAndTopLevelCode() {
        val o = Json.parseToJsonElement(SkydiveProtocol.results(listOf(
            CommandResult("a", true, 5), CommandResult("b", false, 6, "x")))).jsonObject
        val r = o["results"]!!.jsonArray
        assertEquals("succeeded", r[0].jsonObject["status"]!!.jsonPrimitive.content)
        assertEquals("5.0", r[0].jsonObject["timestamp"]!!.jsonPrimitive.content)
        assertTrue("code" !in r[0].jsonObject)
        assertEquals("x", r[1].jsonObject["code"]!!.jsonPrimitive.content)
        assertTrue("event_id" in o)
    }

    /** 坐标按画面像素给,按屏幕比例换算;拖动 = 一笔滑动;scroll 手指往反方向划。 */
    @Test fun driverMapsMouseToTouch() = runBlocking {
        val screen = FakeScreen()
        val d = SkydiveDriver(screen, 540, 1200, 1080, 2400)
        d.execute(Command.Click(Coord(100.0, false), Coord(200.0, false), "left"))
        d.execute(Command.Drag(null, null))
        d.execute(Command.Move(Coord(0.0, true), Coord(-300.0, true)))
        d.execute(Command.Release)
        d.execute(Command.Scroll(null, Coord(100.0, false), Coord(270.0, false), Coord(600.0, false)))
        d.execute(Command.Text("你好"))
        d.execute(Command.Press("cmd+enter"))
        assertEquals(listOf(
            "tapXY 200 400", "swipe 200 400 200 0", "swipe 540 1200 540 1000", "type null null 你好", "key 66",
        ), screen.calls)
    }

    /** 滑动不甩:按距离定时长、越到终点越慢,终点停够 HOLD_MS 再抬手;一笔不超过 32 个点。 */
    @Test fun strokesSettleBeforeLift() {
        for (dist in listOf(80, 600, 2000)) {
            val (pts, ms) = SkydiveDriver.settledStroke(listOf(500 to 2000, 500 to 2000 - dist), 120)
            assertTrue(pts.size <= 32)
            assertEquals(500 to 2000 - dist, pts.last())
            val dt = ms.toDouble() / (pts.size - 1)
            val held = pts.takeLastWhile { it == pts.last() }.size - 1
            assertTrue("dist $dist hold ${held * dt}", held * dt >= SkydiveDriver.HOLD_MS - 1)
            // 终点前最后一段比第一段慢(先快后慢)
            val first = kotlin.math.abs(pts[1].second - pts[0].second)
            val lastMove = kotlin.math.abs(pts[15].second - pts[14].second)
            assertTrue(lastMove <= first)
        }
        val short = SkydiveDriver.settledStroke(listOf(0 to 0, 0 to 200), 0).second
        val long = SkydiveDriver.settledStroke(listOf(0 to 0, 0 to 1600), 0).second
        assertTrue(long > short)
    }

    /** Cmd+空格(Mac 的 Spotlight)换成找 App 的搜索键。 */
    @Test fun cmdSpaceMeansSearch() = runBlocking {
        val screen = FakeScreen()
        SkydiveDriver(screen, 540, 1200, 1080, 2400).execute(Command.Press("cmd+space"))
        assertEquals(listOf("key 84"), screen.calls)
    }

    @Test fun sessionRunsUntilStopAndAcks() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s1"},"transport":{"sdp":"answer"}}"""))
        server.start()
        val link = FakeLink()
        val port = object : SkydivePort {
            override val http = OkHttpClient()
            override suspend fun credentials(fresh: Boolean) = SkydiveCredentials("tok", "acc")
            override suspend fun open(): SkydiveLink = link
        }
        link.messages.send(cmds("""{"type":"computer.click","x":10,"y":20}"""))
        link.messages.send(cmds("""{"type":"computer.stop"}"""))
        val out = SkydiveSession(port, FakeScreen(), url = server.url("/realtime/sd").toString()).run("打开设置", 10_000)
        assertEquals(SkydiveEnd.Done, out.end)
        assertEquals(2, out.executed)
        val req = server.takeRequest()
        assertEquals("Bearer tok", req.getHeader("Authorization"))
        assertEquals("acc", req.getHeader("ChatGPT-Account-ID"))
        assertTrue(req.body.readUtf8().contains("\"platform\":\"macos\""))
        assertEquals("answer", link.answer.await())
        assertTrue(link.sent[0].contains("input.text.append") && link.sent[0].contains("打开设置"))
        // 先说明这是安卓手机:点了输入框直接打字,不会有键盘和光标
        assertTrue(link.sent[0].contains("Android phone") && link.sent[0].contains("no text cursor"))
        assertTrue(link.sent[1].contains("computer.command.results"))
        server.shutdown()
    }

    @Test fun forbiddenMeansNotEligible() = runBlocking {
        val server = MockWebServer()
        server.enqueue(MockResponse().setResponseCode(403).setBody("forbidden"))
        server.start()
        val port = object : SkydivePort {
            override val http = OkHttpClient()
            override suspend fun credentials(fresh: Boolean) = SkydiveCredentials("tok", "acc")
            override suspend fun open(): SkydiveLink = FakeLink()
        }
        val out = SkydiveSession(port, FakeScreen(), url = server.url("/sd").toString()).run("x", 5_000)
        assertEquals(SkydiveEnd.NotEligible, out.end)
        server.shutdown()
    }

    private class FakeLink : SkydiveLink {
        override val offerSdp = "offer"
        override val videoWidth = 540
        override val videoHeight = 1200
        val answer = CompletableDeferred<String>()
        val sent = mutableListOf<String>()
        override suspend fun accept(answerSdp: String) { answer.complete(answerSdp) }
        override suspend fun awaitOpen(timeoutMs: Long) = true
        override val messages = Channel<String>(Channel.UNLIMITED)
        override fun send(text: String): Boolean { sent += text; return true }
        override fun close() {}
    }
}

class SkydiveLiveTest {
    private class Link : SkydiveLink {
        override val offerSdp = "offer"
        override val videoWidth = 540
        override val videoHeight = 1200
        val sent = mutableListOf<String>()
        override suspend fun accept(answerSdp: String) {}
        override suspend fun awaitOpen(timeoutMs: Long) = true
        override val messages = kotlinx.coroutines.channels.Channel<String>(kotlinx.coroutines.channels.Channel.UNLIMITED)
        override fun send(text: String): Boolean { sent += text; return true }
        override fun close() { messages.close() }
    }

    /** 它做完不一定发 computer.stop:在做时一阵没有新指令,就回到「等你说」;停下之后它再发的指令不执行。 */
    @Test fun quietAfterWorkMeansDoneAndStopSkipsCommands() = kotlinx.coroutines.runBlocking {
        val server = okhttp3.mockwebserver.MockWebServer()
        server.enqueue(okhttp3.mockwebserver.MockResponse().setResponseCode(201).setBody("""{"session":{"id":"s"},"transport":{"sdp":"a"}}"""))
        server.start()
        val link = Link()
        val screen = com.wangzan101.mika.core.tool.FakeScreen()
        val port = object : SkydivePort {
            override val http = okhttp3.OkHttpClient()
            override suspend fun credentials(fresh: Boolean) = SkydiveCredentials("t", "a")
            override suspend fun open(): SkydiveLink = link
        }
        val scope = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default)
        val live = SkydiveLive(port, screen, scope, url = server.url("/sd").toString(), quietMs = 300)
        org.junit.Assert.assertTrue(live.start())
        // 连上先发一条手机说明(点了输入框直接打字,不会有键盘和光标),然后才是用户的话
        org.junit.Assert.assertTrue(link.sent[0].contains("Android phone") && link.sent[0].contains("no text cursor"))
        live.say("open settings")
        val cmd = """{"type":"computer.commands","updates":[{"op":"ready","command_id":"c1","command":{"type":"computer.click","x":10,"y":20}}]}"""
        link.messages.send(cmd)
        kotlinx.coroutines.withTimeout(3000) { live.state.first { it == SkydiveLive.State.Idle(done = true) } }
        org.junit.Assert.assertEquals(listOf("tapXY 20 40"), screen.calls)
        live.stop()
        link.messages.send(cmd.replace("c1", "c2"))
        kotlinx.coroutines.withTimeout(3000) { while (link.sent.none { "c2" in it }) kotlinx.coroutines.delay(20) }
        org.junit.Assert.assertTrue(link.sent.last().contains("stopped_by_user"))
        org.junit.Assert.assertEquals(1, screen.calls.size)
        live.close(); scope.cancel(); server.shutdown()
    }
}
