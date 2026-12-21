package com.wangzan101.mika.cap.phone.a11y

/** The identity that must stay stable while an accessibility input commit is in flight. */
internal data class A11yInputEditorKey(
    val displayId: Int,
    val packageName: String?,
    val windowId: Int,
    val className: String?,
    val resourceId: String?,
)

/**
 * Tracks the API 33 input-method session separately from the accessibility window tree.
 *
 * The platform input connection has no window or display identity. The service supplies
 * the currently focused node at every operation, and this state object prevents a stale
 * connection or a second concurrent operation from being used after the session changes.
 */
internal class A11yInputMethodState {
    private var connected = false
    private var editorPackage: String? = null
    private var generation = 0L
    private var inFlight = false

    @Synchronized
    fun connected() {
        connected = true
        generation++
        editorPackage = null
        inFlight = false
    }

    @Synchronized
    fun disconnected() {
        connected = false
        editorPackage = null
        generation++
        inFlight = false
    }

    @Synchronized
    fun started(packageName: String?) {
        if (!connected) return
        editorPackage = packageName
        generation++
        inFlight = false
    }

    @Synchronized
    fun finished() {
        editorPackage = null
        generation++
        inFlight = false
    }

    @Synchronized
    fun begin(target: A11yInputEditorKey, focused: A11yInputEditorKey?): Long? {
        if (!connected || inFlight || target.packageName == null || editorPackage == null ||
            editorPackage != target.packageName || focused != target) return null
        inFlight = true
        return generation
    }

    @Synchronized
    fun stillValid(token: Long, target: A11yInputEditorKey, focused: A11yInputEditorKey?): Boolean =
        connected && inFlight && token == generation && editorPackage == target.packageName && focused == target

    @Synchronized
    fun finish(token: Long) {
        if (inFlight && token == generation) inFlight = false
    }

    @Synchronized
    fun canRead(target: A11yInputEditorKey, focused: A11yInputEditorKey?): Boolean =
        connected && !inFlight && target.packageName != null && editorPackage == target.packageName && focused == target
}
