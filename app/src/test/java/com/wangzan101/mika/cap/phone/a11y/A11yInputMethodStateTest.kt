package com.wangzan101.mika.cap.phone.a11y

import android.text.InputType
import com.wangzan101.mika.cap.phone.a11y.A11yInputMethodState.Delivery
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class A11yInputMethodStateTest {
    private val owner = A11yInputEditorKey(7, 42, "com.example", Any())
    private val state = A11yInputMethodState()
    private val connection = FakeConnection()

    private class FakeConnection : EditorConnection {
        var value: EditorText? = EditorText("旧😀", 0, 3, 3)
        var reads = 0
        var selects = 0
        val commits = mutableListOf<String>()
        var duringRead = {}
        var afterSelect = {}
        var onCommit = {}

        override fun surrounding(): EditorText? {
            reads++
            duringRead()
            return value
        }

        override fun select(length: Int) {
            selects++
            value = EditorText(requireNotNull(value).text, 0, 0, length)
            afterSelect()
        }

        override fun selectAll() {
            selects++
            afterSelect()
        }

        override fun commit(text: String) {
            commits += text
            value = EditorText(text, 0, text.length, text.length)
            onCommit()
        }
    }

    private fun start(target: A11yInputEditorKey = owner, type: Int = InputType.TYPE_CLASS_TEXT) {
        state.start(target.packageName, type, target, connection)
    }

    @Test fun missingOrInconsistentStartNeverBindsToTheRequestedTarget() {
        assertNull(state.editor(owner) { owner })
        val text = InputType.TYPE_CLASS_TEXT
        state.start(owner.packageName, text, null, connection)
        assertFalse(state.active)
        state.start("other", text, owner, connection)
        assertFalse(state.active)
        state.start(owner.packageName, text, owner, null)
        assertFalse(state.active)
        start(owner.copy(displayId = -1))
        assertFalse(state.active)
        start(owner.copy(windowId = -1))
        assertFalse(state.active)
        start(type = InputType.TYPE_NULL)
        assertFalse(state.active)
    }

    @Test fun samePackageAndResourceDoNotIdentifyADisplayWindowOrVirtualChild() {
        start()
        for (other in listOf(owner.copy(displayId = 0), owner.copy(windowId = 43), owner.copy(node = Any()),
            owner.copy(uniqueId = "second"), owner.copy(packageName = "other"))) {
            assertNull(state.editor(other) { other })
            assertNull(state.editor(owner) { other }!!.read())
            assertFalse(state.active)
            start()
        }
        assertEquals(0, connection.reads)
        assertTrue(connection.commits.isEmpty())
    }

    @Test fun mainAndVirtualDisplaysReplaceOnceAndReadTheLiveText() {
        for (display in listOf(0, 7)) {
            val target = owner.copy(displayId = display)
            start(target)
            val editor = state.editor(target) { target.copy() }!!
            assertEquals(Delivery.Sent, editor.replace("你好👋"))
            assertEquals("你好👋", editor.read())
            assertEquals("你好👋", state.editor(target) { target }!!.readAfterCommit())
            assertNull(editor.readAfterCommit())
            assertEquals(Delivery.Uncertain, editor.replace("你好👋"))
        }
        assertEquals(2, connection.selects)
        assertEquals(listOf("你好👋", "你好👋"), connection.commits)
    }

    @Test fun passwordFromEitherSourceIsWriteOnlyEvenIfTheConnectionWouldReturnPlaintext() {
        for (type in listOf(InputType.TYPE_TEXT_VARIATION_PASSWORD, InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD,
            InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD)) {
            start(type = InputType.TYPE_CLASS_TEXT or type or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS)
            assertTrue(state.protects(owner.node))
            assertNull(state.editor(owner) { owner }!!.read())
        }
        start(type = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD)
        assertTrue(state.editor(owner) { owner }!!.secret)
        val secret = owner.copy(secret = true)
        start(secret)
        val editor = state.editor(secret) { secret }!!
        assertNull(editor.read())
        assertEquals(Delivery.Sent, editor.replace("密码🔑"))
        assertNull(editor.read())
        assertEquals(0, connection.reads)
        assertEquals(1, connection.selects)
        assertEquals(listOf("密码🔑"), connection.commits)
    }

    @Test fun invalidSurroundingOrUnconfirmedSelectionAllowsFallbackBeforeCommit() {
        start()
        val editor = state.editor(owner) { owner }!!
        for (value in listOf(null, EditorText("x", -1, 0, 0), EditorText("x", 1, 0, 1),
            EditorText("x", 0, 2, 0), EditorText("x".repeat(SURROUNDING_LIMIT), 0, 0, 0))) {
            connection.value = value
            assertNull(editor.read())
            assertNull(editor.replace("new"))
        }
        connection.value = EditorText("old", 0, 1, 1)
        connection.afterSelect = { connection.value = EditorText("old", 0, 1, 1) }
        assertNull(editor.replace("new"))
        assertTrue(connection.commits.isEmpty())
    }

    @Test fun focusMovesAfterSelectionOrDuringRead() {
        start()
        var focused = owner
        val editor = state.editor(owner) { focused }!!
        connection.afterSelect = { focused = owner.copy(displayId = 0) }
        editor.replace("wrong screen")
        assertTrue(connection.commits.isEmpty())
        assertFalse(state.active)

        start()
        connection.duringRead = { state.focusChanged(owner.displayId, owner.windowId, Any()) }
        assertNull(state.editor(owner) { owner }!!.read())
        assertFalse(state.active)
    }

    @Test fun restartBetweenValidationAndDispatchCannotRedirectEitherConnection() {
        val next = FakeConnection()
        val secret = owner.copy(secret = true)
        start(secret)
        val editor = state.editor(secret) { secret }!!
        connection.afterSelect = { state.start(secret.packageName, InputType.TYPE_CLASS_TEXT, secret, next) }
        assertEquals(Delivery.Uncertain, editor.replace("no"))
        assertTrue(connection.commits.isEmpty())
        assertTrue(next.commits.isEmpty())
        assertEquals(Delivery.Sent, state.editor(secret) { secret }!!.replace("yes"))
        assertEquals(listOf("yes"), next.commits)
    }

    @Test fun focusReturnsToTheSameNodeAfterAWindowSwitchButTheOldSessionStaysInvalid() {
        start()
        val old = state.editor(owner) { owner }!!
        state.focusChanged(owner.displayId, owner.windowId + 1, owner.node)
        state.focusChanged(owner.displayId, owner.windowId, owner.node)
        assertNull(old.read())
        assertNull(old.replace("stale"))
        assertTrue(connection.commits.isEmpty())
        assertFalse(state.active)
    }

    @Test fun disconnectWhileReadingDropsTheResultAndDoesNotBlockTheNewSession() {
        start()
        val reading = CountDownLatch(1)
        val resume = CountDownLatch(1)
        connection.duringRead = { reading.countDown(); resume.await(5, TimeUnit.SECONDS); Unit }
        val editor = state.editor(owner) { owner }!!
        var result: String? = "stale"
        val worker = thread { result = editor.read() }
        try {
            assertTrue(reading.await(5, TimeUnit.SECONDS))
            state.finish()
            assertNull(state.editor(owner) { owner })
            state.start(owner.packageName, InputType.TYPE_CLASS_TEXT, owner, FakeConnection())
            assertEquals("旧😀", state.editor(owner) { owner }!!.read())
        } finally {
            resume.countDown()
            worker.join(5_000)
        }
        assertFalse(worker.isAlive)
        assertNull(result)
        assertNull(editor.replace("late"))
    }

    @Test fun concurrentRetriesAndLostCommitReplyNeverSendTwice() {
        start()
        val editor = state.editor(owner) { owner }!!
        connection.onCommit = { error("reply lost") }
        val workers = List(2) { thread { editor.replace("one") } }
        workers.forEach { it.join(5_000); assertFalse(it.isAlive) }
        assertEquals(Delivery.Uncertain, editor.replace("one"))
        assertEquals(listOf("one"), connection.commits)
    }
}
