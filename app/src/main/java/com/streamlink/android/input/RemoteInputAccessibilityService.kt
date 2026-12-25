package com.streamlink.android.input

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * Bina-root control ka base path. dispatchGesture se tap/swipe/scroll, aur
 * performGlobalAction se Back/Home/Recents. Text focused editable node me jaata hai.
 * (Precise/keyboard-heavy control ke liye Shizuku mode use hota hai — dekho InputController.)
 */
class RemoteInputAccessibilityService : AccessibilityService() {

    private val mainHandler = Handler(Looper.getMainLooper())

    override fun onServiceConnected() {
        Log.i(TAG, "RemoteInputAccessibilityService connected")
        instance = this
    }
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onDestroy() {
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun tap(x: Float, y: Float) {
        // A single-point tap requires a micro-stroke (length > 0) to pass OEM gesture validation
        val path = Path().apply {
            moveTo(x, y)
            lineTo(x, y + 1f)
        }
        dispatch(path, 0, 50)
    }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durationMs: Long) {
        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        dispatch(path, 0, durationMs.coerceIn(50, 3000))
    }

    private fun dispatch(path: Path, start: Long, duration: Long) {
        mainHandler.post {
            try {
                val stroke = GestureDescription.StrokeDescription(path, start, duration)
                val gesture = GestureDescription.Builder().addStroke(stroke).build()
                val dispatched = dispatchGesture(gesture, object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        Log.d(TAG, "dispatchGesture completed at start=$start, dur=$duration")
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        Log.w(TAG, "dispatchGesture cancelled by system")
                    }
                }, null)
                if (!dispatched) {
                    Log.w(TAG, "dispatchGesture returned false (service not ready or invalid gesture)")
                }
            } catch (e: Exception) {
                Log.e(TAG, "Exception during dispatchGesture: $e", e)
            }
        }
    }

    fun globalBack() { mainHandler.post { performGlobalAction(GLOBAL_ACTION_BACK) } }
    fun globalHome() { mainHandler.post { performGlobalAction(GLOBAL_ACTION_HOME) } }
    fun globalRecents() { mainHandler.post { performGlobalAction(GLOBAL_ACTION_RECENTS) } }

    /** Focused editable field me text daalo (append). */
    fun typeText(text: String) {
        mainHandler.post {
            val node = findFocusedNode() ?: return@post
            val existing = node.text?.toString() ?: ""
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    existing + text)
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    fun backspace() {
        mainHandler.post {
            val node = findFocusedNode() ?: return@post
            val t = node.text?.toString() ?: return@post
            if (t.isEmpty()) return@post
            val args = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    t.dropLast(1))
            }
            node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        }
    }

    private fun findFocusedNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow
        val direct = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (direct != null && direct.isEditable) return direct
        if (root != null) {
            val traversed = findFocusedEditable(root)
            if (traversed != null) return traversed
        }
        try {
            for (w in windows) {
                val r = w.root ?: continue
                val f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
                if (f != null && f.isEditable) return f
            }
        } catch (_: Exception) {}
        return null
    }

    private fun findFocusedEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && node.isFocused) return node
        for (i in 0 until node.childCount) {
            findFocusedEditable(node.getChild(i))?.let { return it }
        }
        return null
    }

    companion object {
        private const val TAG = "RemoteInputAcc"
        @JvmStatic @Volatile var instance: RemoteInputAccessibilityService? = null
        fun isRunning() = instance != null
    }
}
