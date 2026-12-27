package ir.nixo.jojophonebridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Path
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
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
            return launchBrowser(launch, "ok:open_chrome")
        }
        return openUrl("https://www.google.com/")
    }

    private fun openUrl(url: String): String {
        if (!CommandParser.validHttpsUrl(url)) return "error:invalid_url"
        // Prefer Chrome explicitly; fall back to the default browser.
        for (pkg in SnapshotTestUx.chromePackages + listOf<String?>(null)) {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            if (pkg != null) intent.setPackage(pkg)
            if (pkg != null && packageManager.getLaunchIntentForPackage(pkg) == null) continue
            return launchBrowser(intent, "ok:open_url")
        }
        return "error:no_browser"
    }

    /**
     * Bring [intent]'s browser to the front and only report ok once a browser
     * really is the foreground window. Android 10+ background-activity-launch
     * (BAL) rules silently swallow startActivity() from a service — it used
     * to return ok:open_chrome while Chrome never appeared and the next
     * snapshot failed not_a_browser. Routes (BrowserLaunchUx): direct when
     * the overlay BAL exemption is granted, otherwise a full-screen-intent
     * notification whose tap/full-screen presentation launches Chrome.
     */
    private fun launchBrowser(intent: Intent, okResult: String): String {
        if (browserInForeground()) {
            // Already there (openUrl still needs the navigation delivered).
            runCatching { startActivity(intent) }
            return okResult
        }
        val nm = getSystemService(NotificationManager::class.java)
        val canFsi = Build.VERSION.SDK_INT < 34 || nm.canUseFullScreenIntent()
        when (BrowserLaunchUx.route(Build.VERSION.SDK_INT, Settings.canDrawOverlays(this), canFsi)) {
            BrowserLaunchUx.Route.DIRECT -> {
                try { startActivity(intent) } catch (_: ActivityNotFoundException) { return "error:no_browser" }
                if (awaitBrowserForeground()) return okResult
                postFullScreenLaunch(nm, intent)
            }
            BrowserLaunchUx.Route.FULL_SCREEN_INTENT -> postFullScreenLaunch(nm, intent)
            BrowserLaunchUx.Route.DIRECT_THEN_FULL_SCREEN -> {
                runCatching { startActivity(intent) }
                if (awaitBrowserForeground(1_500)) return okResult
                postFullScreenLaunch(nm, intent)
            }
        }
        return if (awaitBrowserForeground(4_000)) okResult else BrowserLaunchUx.BLOCKED
    }

    private fun browserInForeground(): Boolean =
        BrowserAllowlist.allows(rootInActiveWindow?.packageName?.toString())

    private fun awaitBrowserForeground(timeoutMs: Long = 3_000): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (browserInForeground()) return true
            Thread.sleep(200)
        }
        return browserInForeground()
    }

    /** High-importance notification carrying the browser launch as a
     * full-screen intent. Screen off/locked: Android presents it full-screen
     * and launches Chrome. Screen on: heads-up — one tap opens Chrome. */
    private fun postFullScreenLaunch(nm: NotificationManager, intent: Intent) {
        nm.createNotificationChannel(
            NotificationChannel(LAUNCH_CHANNEL, "باز کردن مرورگر", NotificationManager.IMPORTANCE_HIGH))
        val pending = PendingIntent.getActivity(this, 7, intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(this, LAUNCH_CHANNEL)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Jojo: باز کردن کروم")
            .setContentText("برای باز شدن کروم روی این اعلان بزنید.")
            .setCategory(Notification.CATEGORY_CALL)
            .setFullScreenIntent(pending, true)
            .setContentIntent(pending)
            .setAutoCancel(true)
            .setTimeoutAfter(30_000)
            .build()
        nm.notify(LAUNCH_NOTIFICATION_ID, notification)
    }

    companion object {
        private const val LAUNCH_CHANNEL = "browser_launch"
        private const val LAUNCH_NOTIFICATION_ID = 2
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
