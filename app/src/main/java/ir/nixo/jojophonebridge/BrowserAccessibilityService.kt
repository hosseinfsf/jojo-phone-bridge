package ir.nixo.jojophonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Path
import android.net.Uri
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
        // openChrome/openUrl are the way INTO a browser, so they must not
        // require a browser already in the foreground. Consent + accessibility
        // gates in BridgeState still apply before this is reached.
        when (command) {
            BridgeCommand.OpenChrome -> return openChrome()
            is BridgeCommand.OpenUrl -> return openUrl(command.url)
            else -> {}
        }
        val root = rootInActiveWindow ?: return "error:no_window"
        if (!BrowserAllowlist.allows(root.packageName?.toString())) return "error:not_a_browser"
        return when (command) {
            is BridgeCommand.Tap -> if (tap(command.x, command.y)) "ok:tap" else "error:tap_failed"
            is BridgeCommand.TapText -> tapText(root, command.text)
            is BridgeCommand.TypeText -> typeText(root, command.text)
            is BridgeCommand.Scroll -> scroll(root, command.forward)
            BridgeCommand.Snapshot -> snapshot(root)
            BridgeCommand.OpenChrome, is BridgeCommand.OpenUrl -> "error:unreachable"
            BridgeCommand.Back -> if (performGlobalAction(GLOBAL_ACTION_BACK)) "ok:back" else "error:back_failed"
        }
    }

    private fun openChrome(): String {
        for (pkg in SnapshotTestUx.chromePackages) {
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            try { startActivity(launch); return "ok:open_chrome" }
            catch (_: ActivityNotFoundException) { /* try next */ }
        }
        return openUrl("https://www.google.com/")
    }

    private fun openUrl(url: String): String {
        if (!CommandParser.validHttpsUrl(url)) return "error:invalid_url"
        // Prefer Chrome explicitly; fall back to the default browser.
        for (pkg in SnapshotTestUx.chromePackages + listOf<String?>(null)) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (pkg != null) intent.setPackage(pkg)
            try { startActivity(intent); return "ok:open_url" }
            catch (_: ActivityNotFoundException) { /* try next */ }
        }
        return "error:no_browser"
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
