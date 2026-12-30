package com.hotspotbridge.modules.screen

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.graphics.Path
import android.graphics.Point
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

/**
 * AccessibilityService providing touch, swipe, navigation, and text input ONLY while
 * an approved HotspotBridge session holds `screen_control` permission.
 *
 * All coordinates are normalized (`0.0..1.0`) and mapped to the live display dimensions
 * so portrait/landscape rotation stays accurate.
 */
class BridgeAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        Log.i(TAG, "BridgeAccessibilityService connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event snooping required; service is used strictly for approved input injection.
    }

    override fun onInterrupt() {
        // No ongoing speech/feedback to interrupt.
    }

    override fun onDestroy() {
        if (instance === this) {
            instance = null
        }
        Log.i(TAG, "BridgeAccessibilityService destroyed")
        super.onDestroy()
    }

    fun executeCommand(command: ScreenInputCommand): Boolean {
        return when (command) {
            is ScreenInputCommand.Tap -> performTap(command.x, command.y)
            is ScreenInputCommand.Swipe -> performSwipe(
                command.x1, command.y1, command.x2, command.y2, command.durationMs
            )
            is ScreenInputCommand.GlobalAction -> performNamedGlobalAction(command.action)
            is ScreenInputCommand.Text -> injectText(command.text)
        }
    }

    private fun performTap(normX: Float, normY: Float): Boolean {
        val (w, h) = currentScreenSize()
        val x = (normX * w).coerceIn(0f, (w - 1).coerceAtLeast(1).toFloat())
        val y = (normY * h).coerceIn(0f, (h - 1).coerceAtLeast(1).toFloat())

        val path = Path().apply { moveTo(x, y) }
        val stroke = GestureDescription.StrokeDescription(path, 0L, 45L)
        return dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            null,
            null
        )
    }

    private fun performSwipe(
        x1Norm: Float,
        y1Norm: Float,
        x2Norm: Float,
        y2Norm: Float,
        durationMs: Long
    ): Boolean {
        val (w, h) = currentScreenSize()
        val x1 = (x1Norm * w).coerceIn(0f, (w - 1).coerceAtLeast(1).toFloat())
        val y1 = (y1Norm * h).coerceIn(0f, (h - 1).coerceAtLeast(1).toFloat())
        val x2 = (x2Norm * w).coerceIn(0f, (w - 1).coerceAtLeast(1).toFloat())
        val y2 = (y2Norm * h).coerceIn(0f, (h - 1).coerceAtLeast(1).toFloat())

        val path = Path().apply {
            moveTo(x1, y1)
            lineTo(x2, y2)
        }
        val stroke = GestureDescription.StrokeDescription(path, 0L, durationMs)
        return dispatchGesture(
            GestureDescription.Builder().addStroke(stroke).build(),
            null,
            null
        )
    }

    private fun performNamedGlobalAction(name: String): Boolean {
        val actionId = when (name) {
            "back" -> GLOBAL_ACTION_BACK
            "home" -> GLOBAL_ACTION_HOME
            "recents" -> GLOBAL_ACTION_RECENTS
            "notifications" -> GLOBAL_ACTION_NOTIFICATIONS
            else -> return false
        }
        return performGlobalAction(actionId)
    }

    private fun injectText(text: String): Boolean {
        val root = rootInActiveWindow
        val focused = root?.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused != null && focused.isEditable) {
            val current = focused.text?.toString().orEmpty()
            val args = Bundle().apply {
                putCharSequence(
                    AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE,
                    current + text
                )
            }
            if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) {
                return true
            }
            // Clipboard paste fallback for nodes that reject ACTION_SET_TEXT.
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            cm?.setPrimaryClip(ClipData.newPlainText("HotspotBridge", text))
            return focused.performAction(AccessibilityNodeInfo.ACTION_PASTE)
        }
        // If no editable focus is available, place text on clipboard so the user can paste.
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        cm?.setPrimaryClip(ClipData.newPlainText("HotspotBridge", text))
        return cm != null
    }

    private fun currentScreenSize(): Pair<Int, Int> {
        val wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = wm.currentWindowMetrics.bounds
            bounds.width().coerceAtLeast(1) to bounds.height().coerceAtLeast(1)
        } else {
            val dm = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(dm)
            val point = Point(dm.widthPixels, dm.heightPixels)
            point.x.coerceAtLeast(1) to point.y.coerceAtLeast(1)
        }
    }

    companion object {
        private const val TAG = "BridgeA11yService"

        @Volatile
        var instance: BridgeAccessibilityService? = null
            private set

        fun isEnabled(context: Context): Boolean {
            if (instance != null) return true
            val enabled = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            ).orEmpty()
            val component = ComponentName(context, BridgeAccessibilityService::class.java)
            return enabled.contains(component.flattenToString(), ignoreCase = true) ||
                enabled.contains(component.flattenToShortString(), ignoreCase = true)
        }
    }
}

