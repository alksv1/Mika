package com.wangzan101.mika.cap.phone.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.InputMethod
import android.os.Build
import android.view.inputmethod.EditorInfo
import androidx.annotation.RequiresApi

/** Input method bridge owned by Mika's accessibility service on Android 13 and newer. */
@RequiresApi(Build.VERSION_CODES.TIRAMISU)
internal class MikaInputMethod(
    service: AccessibilityService,
    private val state: A11yInputMethodState,
) : InputMethod(service) {
    override fun onStartInput(attribute: EditorInfo, restarting: Boolean) {
        state.started(attribute.packageName)
        super.onStartInput(attribute, restarting)
    }

    override fun onFinishInput() {
        state.finished()
        super.onFinishInput()
    }
}
