package ir.nixo.jojophonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Bundle
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo

class BrowserAccessibilityService : AccessibilityService() {
    override fun onServiceConnected() { BridgeState.service = this }
    override fun onDestroy() { if (BridgeState.service === this) BridgeState.service = null; super.onDestroy() }
    override fun onInterrupt() {}
    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // No event logging, no screen recording, no keylogging. Events are ignored;
        // the tree is read only on an explicit, consented snapshot command.
    }

    fun execute(command: BridgeCommand): String {
        val root = rootInActiveWindow ?: return "error:no_window"
        if (!BrowserAllowlist.allows(root.packageName?.toString())) return "error:not_a_browser"
        return when (command) {
            is BridgeCommand.Tap -> if (tap(command.x, command.y)) "ok:tap" else "error:tap_failed"
            is BridgeCommand.TapText -> tapText(root, command.text)
            is BridgeCommand.TypeText -> typeText(root, command.text)
            is BridgeCommand.Scroll -> scroll(root, command.forward)
            BridgeCommand.Snapshot -> snapshot(root)
            BridgeCommand.Back -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "ok:back" else "error:back_failed"
        }
    }

    private fun tap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
        return dispatchGesture(gesture, null, null)
    }

    private fun tapText(root: AccessibilityNodeInfo, text: String): String {
        val nodes = root.findAccessibilityNodeInfosByText(text)
        val node = nodes.firstOrNull { it.isVisibleToUser } ?: return "error:text_not_found"
        var cur: AccessibilityNodeInfo? = node
        while (cur != null && !cur.isClickable) cur = cur.parent
        val target = cur ?: node
        return if (target.performAction(AccessibilityNodeInfo.ACTION_CLICK)) "ok:tap_text" else "error:click_failed"
    }

    private fun typeText(root: AccessibilityNodeInfo, text: String): String {
        val focused = root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT) ?: return "error:no_focused_field"
        if (focused.isPassword) return "error:password_field_blocked"
        val args = Bundle().apply { putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text) }
        return if (focused.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)) "ok:type" else "error:type_failed"
    }

    private fun scroll(root: AccessibilityNodeInfo, forward: Boolean): String {
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        fun dfs(node: AccessibilityNodeInfo): Boolean {
            if (node.isScrollable && node.performAction(action)) return true
            for (i in 0 until node.childCount) node.getChild(i)?.let { if (dfs(it)) return true }
            return false
        }
        return if (dfs(root)) "ok:scroll" else "error:not_scrollable"
    }

    private fun snapshot(root: AccessibilityNodeInfo): String {
        val out = StringBuilder(); var count = 0
        fun dfs(node: AccessibilityNodeInfo, depth: Int) {
            if (count++ > 300 || out.length > 12000) return
            val label = when {
                node.isPassword -> "[password field]"
                !node.text.isNullOrBlank() -> node.text.toString()
                !node.contentDescription.isNullOrBlank() -> node.contentDescription.toString()
                else -> null
            }
            if (label != null && node.isVisibleToUser) {
                out.append("  ".repeat(depth.coerceAtMost(8))).append(label.take(200))
                if (node.isClickable) out.append(" [tap]")
                if (node.isEditable) out.append(" [input]")
                out.append('\n')
            }
            for (i in 0 until node.childCount) node.getChild(i)?.let { dfs(it, depth + 1) }
        }
        dfs(root, 0)
        return "snapshot:\n$out"
    }
}
