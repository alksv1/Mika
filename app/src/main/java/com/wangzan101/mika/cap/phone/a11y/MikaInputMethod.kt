package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.InputMethod
import android.graphics.Rect
import android.os.Build
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class MikaInputMethod(private val service: ScreenAccessibility) : InputMethod(service) {
    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        if (service.inputMethod !== this || ScreenAccessibility.instance.value !== service) return
        service.editorState.finish()
        val connection = currentInputConnection ?: return
        val owner = runCatching { service.inputFocus() }.getOrNull() ?: return
        if (owner.packageName != attribute.packageName) return
        // 有资源 ID 的原生框还要和 EditorInfo 对上。WebView 的虚拟子节点常常没有自己的资源 ID。
        if (attribute.fieldId > 0 && owner.resourceId != null) {
            val name = runCatching {
                service.packageManager.getResourcesForApplication(owner.packageName).getResourceName(attribute.fieldId)
            }.getOrNull()
            if (name != owner.resourceId) return
        }
        service.editorState.start(attribute.packageName, attribute.inputType, owner, object : EditorConnection {
            override fun surrounding(): EditorText? {
                val value = connection.getSurroundingText(SURROUNDING_LIMIT, SURROUNDING_LIMIT, 0) ?: return null
                return EditorText(value.text.toString(), value.offset, value.selectionStart, value.selectionEnd)
            }

            override fun select(length: Int) = connection.setSelection(0, length)
            override fun selectAll() = connection.performContextMenuAction(android.R.id.selectAll)
            override fun commit(text: String) = connection.commitText(text, 1, null)
        })
    }

    override fun onFinishInput() {
        if (service.inputMethod === this) service.editorState.finish()
    }
}

@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun AccessibilityNodeInfo.editorKey(displayId: Int): A11yInputEditorKey? {
    val pkg = packageName?.toString() ?: return null
    if (!isVisibleToUser || !isEnabled || !isFocused) return null
    return A11yInputEditorKey(
        displayId, windowId, pkg, this, uniqueId, viewIdResourceName, className?.toString(),
        secret = isPassword || passwordInput(inputType),
    )
}

/**
 * EditorInfo 没有窗口和屏号。同包可能同时开在主屏和任务屏,从系统全局输入焦点反查窗口和屏,
 * 再核对该窗口自己的焦点。这里不接受任务提供的屏号或节点。
 */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
private fun ScreenAccessibility.inputFocus(): A11yInputEditorKey? {
    val focus = findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return null
    if (!focus.refresh()) return null
    val windows = windowsOnAllDisplays
    var focusedWindow: AccessibilityWindowInfo? = null
    for (i in 0 until windows.size()) {
        for (window in windows.valueAt(i)) {
            if (!window.isFocused) continue
            if (focusedWindow != null || window.displayId != windows.keyAt(i)) return null
            focusedWindow = window
        }
    }
    val window = focusedWindow ?: return null
    if (window.type != AccessibilityWindowInfo.TYPE_APPLICATION || window.id != focus.windowId) return null
    val root = window.root ?: return null
    if (root.packageName?.toString() != focus.packageName?.toString() ||
        root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) != focus) return null
    return focus.editorKey(window.displayId)
}

/** 任务侧独立指定目标。服务重连、交还用户、目标屏销毁或任一焦点变化时旧连接失效。 */
internal fun AndroidScreen.inputEditor(node: AccessibilityNodeInfo): A11yInputMethodState.Editor? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
    val service = ScreenAccessibility.instance.value ?: return null
    val displayAtStart = display.current ?: return null
    val target = runCatching { node.editorKey(displayAtStart.displayId) }.getOrNull() ?: return null
    return service.editorState.editor(target) {
        if (ScreenAccessibility.instance.value !== service || service.inputMethod == null || display.current !== displayAtStart ||
            handedOver() || appAccess.current().denial(target.packageName) != null ||
            !node.refresh() || node.editorKey(displayId) != target ||
            !Rect().also(node::getBoundsInScreen).intersect(0, 0, screenWidth, screenHeight)
        ) null else service.inputFocus()
    }
}

internal val AccessibilityNodeInfo.secretEditor: Boolean
    get() = isPassword || passwordInput(inputType) ||
        (isFocused && ScreenAccessibility.instance.value?.editorState?.protects(this) == true)
