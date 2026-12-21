package com.wangzan101.mika.cap.phone.a11y

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class A11yInputMethodStateTest {
    private val editor = A11yInputEditorKey(7, "com.example", 42, "android.widget.EditText", "com.example:id/input")

    @Test fun sessionMustBeConnectedAndStartedBeforeCommit() {
        val state = A11yInputMethodState()
        assertNull(state.begin(editor, editor))

        state.connected()
        assertNull(state.begin(editor, editor))

        state.started(editor.packageName)
        val token = state.begin(editor, editor)
        assertTrue(token != null)
        assertTrue(state.stillValid(token!!, editor, editor))
        state.finish(token)
    }

    @Test fun displayOrWindowMismatchRejectsTheOperation() {
        val state = A11yInputMethodState()
        state.connected()
        state.started(editor.packageName)

        val otherDisplay = editor.copy(displayId = 8)
        val otherWindow = editor.copy(windowId = 43)
        assertNull(state.begin(editor, otherDisplay))
        assertNull(state.begin(editor, otherWindow))
    }

    @Test fun onlyOneCommitMayBeInFlightAndSessionChangesInvalidateIt() {
        val state = A11yInputMethodState()
        state.connected()
        state.started(editor.packageName)

        val token = state.begin(editor, editor)!!
        assertNull(state.begin(editor, editor))
        assertTrue(state.stillValid(token, editor, editor))

        state.started(editor.packageName)
        assertFalse(state.stillValid(token, editor, editor))
        state.finish(token)

        val next = state.begin(editor, editor)
        assertTrue(next != null)
        state.disconnected()
        assertFalse(state.stillValid(next!!, editor, editor))
        assertEquals(null, state.begin(editor, editor))
    }

    @Test fun packageMismatchRejectsTheOperation() {
        val state = A11yInputMethodState()
        state.connected()
        state.started("com.other")
        assertNull(state.begin(editor, editor))
    }
}
