package com.screentime.remote.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Path
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.Toast
import com.screentime.remote.webrtc.RemoteCommand

class RemoteControlAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.d(TAG, "RemoteControlAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Not needed — we only use this service to inject remote gestures, text, and global actions
    }

    override fun onInterrupt() {
        Log.d(TAG, "RemoteControlAccessibilityService interrupted")
    }

    override fun onDestroy() {
        super.onDestroy()
        if (instance == this) instance = null
    }

    fun executeCommand(command: RemoteCommand) {
        when (command) {
            is RemoteCommand.Tap -> {
                val (x, y) = toScreenCoords(command.nx, command.ny)
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 50L)
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            }
            is RemoteCommand.LongPress -> {
                val (x, y) = toScreenCoords(command.nx, command.ny)
                val path = Path().apply { moveTo(x, y) }
                val stroke = GestureDescription.StrokeDescription(path, 0L, 650L)
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            }
            is RemoteCommand.Swipe -> {
                val (x1, y1) = toScreenCoords(command.nx1, command.ny1)
                val (x2, y2) = toScreenCoords(command.nx2, command.ny2)
                val path = Path().apply {
                    moveTo(x1, y1)
                    lineTo(x2, y2)
                }
                val stroke = GestureDescription.StrokeDescription(path, 0L, command.durationMs)
                dispatchGesture(GestureDescription.Builder().addStroke(stroke).build(), null, null)
            }
            is RemoteCommand.GlobalAction -> {
                when (command.key.uppercase()) {
                    "BACK" -> performGlobalAction(GLOBAL_ACTION_BACK)
                    "HOME" -> performGlobalAction(GLOBAL_ACTION_HOME)
                    "RECENTS" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
                    "NOTIFICATIONS" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
                }
            }
            is RemoteCommand.TextInput -> {
                injectTextIntoFocusedField(command.text)
            }
            else -> {}
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())

    private fun injectTextIntoFocusedField(text: String) {
        mainHandler.post {
            try {
                // Always copy to clipboard on main thread so user can paste if needed
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("RemoteText", text))

                // Search rootInActiveWindow first, then all interactive windows
                var target = rootInActiveWindow?.let { findEditableTarget(it) }
                if (target == null) {
                    for (win in windows) {
                        val root = win.root ?: continue
                        target = findEditableTarget(root)
                        if (target != null) break
                    }
                }

                if (target != null) {
                    val args = Bundle().apply {
                        putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
                    }
                    val setOk = target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
                    if (!setOk) {
                        val pasteOk = target.performAction(AccessibilityNodeInfo.ACTION_PASTE)
                        if (!pasteOk) {
                            Toast.makeText(this, "Text copied — tap Paste", Toast.LENGTH_SHORT).show()
                        }
                    }
                } else {
                    Log.w(TAG, "No focused editable input field found — copied to clipboard")
                    Toast.makeText(this, "Tap a text box first (text copied)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to inject text: ${e.message}")
            }
        }
    }

    private fun findEditableTarget(root: AccessibilityNodeInfo): AccessibilityNodeInfo? {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) return focused
        return findFirstEditableFocused(root)
    }

    private fun findFirstEditableFocused(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.isEditable && (node.isFocused || node.isAccessibilityFocused)) return node
        for (i in 0 until node.childCount) {
            val found = findFirstEditableFocused(node.getChild(i))
            if (found != null) return found
        }
        return null
    }

    private fun toScreenCoords(nx: Float, ny: Float): Pair<Float, Float> {
        val (w, h) = getRealScreenSize(this)
        val x = (nx.coerceIn(0f, 1f) * (w - 1)).coerceAtLeast(0f)
        val y = (ny.coerceIn(0f, 1f) * (h - 1)).coerceAtLeast(0f)
        return x to y
    }

    companion object {
        private const val TAG = "RemoteAccessibility"

        @Volatile
        var instance: RemoteControlAccessibilityService? = null
            private set

        fun isEnabled(): Boolean = instance != null

        @Suppress("DEPRECATION")
        fun getRealScreenSize(context: Context): Pair<Int, Int> {
            val wm = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bounds = wm.currentWindowMetrics.bounds
                bounds.width() to bounds.height()
            } else {
                val dm = DisplayMetrics()
                wm.defaultDisplay.getRealMetrics(dm)
                dm.widthPixels to dm.heightPixels
            }
        }
    }
}
