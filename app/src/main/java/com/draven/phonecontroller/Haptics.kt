package com.draven.phonecontroller

import android.os.Build
import android.view.HapticFeedbackConstants
import android.view.View

/**
 * Subtle tactile micro-haptics (0.3.12). Uses View.performHapticFeedback so it requires zero extra
 * permissions, respects Samsung/Android system haptic settings automatically, and never throws.
 */
object Haptics {
    /** Ultra-light tick when Swype catches your voice or starts listening. */
    fun tick(view: View?) {
        if (view == null) return
        try {
            val code = if (Build.VERSION.SDK_INT >= 27) HapticFeedbackConstants.TEXT_HANDLE_MOVE
            else HapticFeedbackConstants.CLOCK_TICK
            view.performHapticFeedback(code)
        } catch (_: Throwable) { }
    }

    /** Crisp micro-click when Swype taps on screen or a call button is pressed. */
    fun tap(view: View?) {
        if (view == null) return
        try {
            val code = if (Build.VERSION.SDK_INT >= 23) HapticFeedbackConstants.CONTEXT_CLICK
            else HapticFeedbackConstants.VIRTUAL_KEY
            view.performHapticFeedback(code)
        } catch (_: Throwable) { }
    }

    /** Gentle confirmation pulse when Swype begins replying or completes a task. */
    fun confirm(view: View?) {
        if (view == null) return
        try {
            val code = if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM
            else HapticFeedbackConstants.KEYBOARD_TAP
            view.performHapticFeedback(code)
        } catch (_: Throwable) { }
    }
}
