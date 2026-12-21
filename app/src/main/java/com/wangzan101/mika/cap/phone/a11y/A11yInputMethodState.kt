package com.wangzan101.mika.cap.phone.a11y

import android.text.InputType

/** node 用 AccessibilityNodeInfo 的节点身份比较。同一窗口的两个虚拟节点可能同类、同位置、都没有资源 ID。 */
internal data class A11yInputEditorKey(
    val displayId: Int,
    val windowId: Int,
    val packageName: String,
    val node: Any,
    val uniqueId: String? = null,
    val resourceId: String? = null,
    val className: String? = null,
    val secret: Boolean = false,
)

internal fun passwordInput(type: Int): Boolean {
    val variation = type and InputType.TYPE_MASK_VARIATION
    return when (type and InputType.TYPE_MASK_CLASS) {
        InputType.TYPE_CLASS_TEXT -> variation == InputType.TYPE_TEXT_VARIATION_PASSWORD ||
            variation == InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD || variation == InputType.TYPE_TEXT_VARIATION_WEB_PASSWORD
        InputType.TYPE_CLASS_NUMBER -> variation == InputType.TYPE_NUMBER_VARIATION_PASSWORD
        else -> false
    }
}

/** 上限比 phone_type_text 的最长正文多一个字符。截断、偏移未知、选区越界都不能拿来整框替换或核对。 */
internal const val SURROUNDING_LIMIT = 10_001

internal class EditorText(val text: String, val offset: Int, val start: Int, val end: Int) {
    fun complete() = offset == 0 && text.length < SURROUNDING_LIMIT && start in 0..text.length && end in 0..text.length

    fun allSelected() = minOf(start, end) == 0 && maxOf(start, end) == text.length
}

internal interface EditorConnection {
    fun surrounding(): EditorText?
    fun select(length: Int)
    fun selectAll()
    fun commit(text: String)
}

/** 每次 start(包括同框重启)都创建新会话。慢查询不持有状态锁,允许 finish / 断连立即作废旧会话。 */
internal class A11yInputMethodState {
    internal class Session(val owner: A11yInputEditorKey, val connection: EditorConnection, val secret: Boolean) {
        var pendingReadback = false
    }

    @Volatile private var current: Session? = null

    @Synchronized
    fun start(pkg: String?, inputType: Int, observed: A11yInputEditorKey?, connection: EditorConnection?) {
        current = if (observed == null || observed.displayId < 0 || observed.windowId < 0 ||
            pkg.isNullOrBlank() || observed.packageName != pkg || inputType == InputType.TYPE_NULL || connection == null
        ) null else Session(observed, connection, observed.secret || passwordInput(inputType))
    }

    @Synchronized
    fun finish() {
        current = null
    }

    fun protects(node: Any): Boolean {
        val session = current ?: return false
        return session.secret && session.owner.node == node
    }

    @Synchronized
    fun focusChanged(displayId: Int, windowId: Int, node: Any?) {
        val owner = current?.owner ?: return
        if (displayId != owner.displayId || windowId != owner.windowId || node != owner.node) current = null
    }

    val active get() = current != null

    fun editor(target: A11yInputEditorKey, observe: () -> A11yInputEditorKey?): Editor? {
        val session = current ?: return null
        if (session.owner != target) return null
        return Editor(session, observe)
    }

    enum class Delivery { Sent, Uncertain }

    /** 一次动作拿到的连接固定在 start 时,即使同包同框重新 start 也绝不改用新连接。 */
    inner class Editor(private val session: Session, private val observe: () -> A11yInputEditorKey?) {
        val secret get() = session.secret
        private var attempted = false

        private fun valid(): Boolean {
            if (current !== session) return false
            val focused = runCatching { observe() }.getOrNull()
            return synchronized(this@A11yInputMethodState) {
                if (current !== session) return@synchronized false
                if (focused != session.owner) current = null
                current === session
            }
        }

        private fun surrounding(): EditorText? {
            if (secret || !valid()) return null
            val result = runCatching { session.connection.surrounding() }.getOrNull() ?: return null
            return result.takeIf { it.complete() && valid() }
        }

        fun read(): String? = synchronized(session) { surrounding()?.text }

        /** 只给提交后判动作效果的那次读屏补一次,不在此后的每次读屏里查询用户正在输入的内容。 */
        fun readAfterCommit(): String? = synchronized(session) {
            if (!session.pendingReadback) return null
            session.pendingReadback = false
            surrounding()?.text
        }

        /** 只有还没尝试提交时才能退回原路径。commitText 是无回执调用,抛异常也不能补发。 */
        fun replace(text: String): Delivery? = synchronized(session) {
            if (attempted) return Delivery.Uncertain
            val connection = session.connection
            if (secret) {
                if (!valid()) return null
                // 不查询密码长度或内容。全选和提交都发给这次 start 捕获的连接。
                if (runCatching { connection.selectAll() }.isFailure) return Delivery.Uncertain
            } else {
                val before = surrounding() ?: return null
                if (!before.allSelected()) {
                    if (runCatching { connection.select(before.text.length) }.isFailure) return null
                    val selected = surrounding() ?: return null
                    if (!selected.allSelected() || before.text != selected.text) return null
                }
            }
            if (!valid()) return Delivery.Uncertain
            synchronized(this@A11yInputMethodState) {
                if (current !== session) return Delivery.Uncertain
                attempted = true
                try {
                    connection.commit(text)
                    session.pendingReadback = !secret
                    Delivery.Sent
                } catch (_: Exception) {
                    Delivery.Uncertain
                }
            }
        }
    }
}
