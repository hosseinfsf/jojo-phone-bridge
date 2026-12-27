package ir.nixo.jojophonebridge

import android.Manifest
import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

class MainActivity : Activity() {
    private lateinit var status: TextView
    private lateinit var result: TextView
    private lateinit var snapshotButton: Button
    private val handler = Handler(Looper.getMainLooper())
    private var snapshotPending = false
    private var toast: Toast? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(48, 48, 48, 48) }
        fun text(s: String, size: Float = 16f) = TextView(this).apply { text = s; textSize = size }.also { col.addView(it) }
        fun button(s: String, fn: () -> Unit) = Button(this).apply { text = s; setOnClickListener { fn(); refresh() } }.also { col.addView(it) }
        text("Jojo Phone Bridge", 24f)
        text("فقط مرورگر گوشی. بدون رضایت صریح شما هیچ دستوری اجرا نمی‌شود؛ هر رضایت ۱۵ دقیقه است و هر لحظه قابل توقف است. فیلد رمز عبور مسدود است.")
        status = text("")
        result = text("").apply { setTextIsSelectable(true) }
        button("۱) فعال‌کردن Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("۲) رضایت ۱۵ دقیقه‌ای و شروع") {
            BridgeState.consent.grant(15)
            startForegroundService(Intent(this, BridgeForegroundService::class.java))
            result.text = "رضایت فعال شد. حالا دکمه Snapshot را بزنید؛ کروم خودش باز می‌شود."
        }
        button("توقف فوری") {
            cancelSnapshotTest()
            BridgeState.consent.revoke()
            stopService(Intent(this, BridgeForegroundService::class.java))
            result.text = "متوقف شد."
        }
        val code = text("")
        button("ساخت کد جفت‌سازی (۵ دقیقه)") { code.text = "کد جفت‌سازی: " + BridgeState.pairing.issue() }
        text("تست محلی:")
        text("Snapshot خودش کروم را باز می‌کند، ۵ ثانیه با شمارش معکوس صبر می‌کند و بعد اجرا می‌شود؛ لازم نیست دستی بین برنامه‌ها جابه‌جا شوید. نتیجه بعد از اجرا همین‌جا نشان داده می‌شود.")
        val input = EditText(this).apply { hint = "متن برای تایپ یا لمس" }; col.addView(input)
        snapshotButton = button(SnapshotTestUx.buttonText()) { startSnapshotTest() }
        button("لمس متن بالا") { result.text = SnapshotTestUx.resultText(BridgeState.execute(BridgeCommand.TapText(input.text.toString()))) }
        button("تایپ متن بالا") { result.text = SnapshotTestUx.resultText(BridgeState.execute(BridgeCommand.TypeText(input.text.toString()))) }
        button("اسکرول پایین") { result.text = SnapshotTestUx.resultText(BridgeState.execute(BridgeCommand.Scroll(true))) }
        button("اسکرول بالا") { result.text = SnapshotTestUx.resultText(BridgeState.execute(BridgeCommand.Scroll(false))) }
        setContentView(ScrollView(this).apply { addView(col) })
        refresh()
    }

    /**
     * Open Chrome first, count down ۵→۱ (button + result + notification + toast,
     * so it stays visible after Chrome comes to the front), then execute Snapshot
     * while Chrome — not this app — is the foreground window.
     */
    private fun startSnapshotTest() {
        if (snapshotPending) return
        if (BridgeState.service == null) { result.text = SnapshotTestUx.resultText("error:accessibility_off"); return }
        if (!BridgeState.consent.active()) { result.text = SnapshotTestUx.resultText("error:consent_inactive"); return }
        if (!openChrome()) {
            result.text = "کروم روی گوشی پیدا نشد؛ یک مرورگر نصب کنید یا کروم را فعال کنید و دوباره بزنید."
            return
        }
        snapshotPending = true
        snapshotButton.isEnabled = false
        scheduleCountdown(SnapshotTestUx.DELAY_SECONDS)
    }

    private fun scheduleCountdown(remaining: Int) {
        if (!snapshotPending) return
        if (remaining <= 0) { finishSnapshotTest(); return }
        val message = SnapshotTestUx.countdownText(remaining)
        snapshotButton.text = SnapshotTestUx.buttonText(remaining)
        result.text = message
        BridgeForegroundService.updateText(this, message)
        showToast(message)
        handler.postDelayed({ scheduleCountdown(remaining - 1) }, 1_000L)
    }

    private fun finishSnapshotTest() {
        snapshotPending = false
        snapshotButton.isEnabled = true
        snapshotButton.text = SnapshotTestUx.buttonText()
        val raw = BridgeState.execute(BridgeCommand.Snapshot)
        val message = SnapshotTestUx.resultText(raw)
        result.text = message
        BridgeForegroundService.updateText(this,
            if (raw.startsWith("snapshot:")) "✅ Snapshot انجام شد؛ نتیجه در برنامه است."
            else message.take(120))
        showToast(if (raw.startsWith("snapshot:")) "✅ Snapshot انجام شد" else message.take(120))
        refresh()
        // Bring the result back into view; if Android blocks the background
        // launch, the toast/notification above tell the user where it is.
        runCatching {
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
        }
    }

    private fun cancelSnapshotTest() {
        if (!snapshotPending) return
        snapshotPending = false
        handler.removeCallbacksAndMessages(null)
        if (::snapshotButton.isInitialized) {
            snapshotButton.isEnabled = true
            snapshotButton.text = SnapshotTestUx.buttonText()
        }
    }

    private fun openChrome(): Boolean {
        for (pkg in SnapshotTestUx.chromePackages) {
            val launch = packageManager.getLaunchIntentForPackage(pkg) ?: continue
            launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            try { startActivity(launch); return true } catch (_: ActivityNotFoundException) { /* try next */ }
        }
        // No Chrome variant installed: fall back to the default browser.
        return try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://www.google.com/"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            true
        } catch (_: ActivityNotFoundException) { false }
    }

    private fun showToast(message: String) {
        toast?.cancel()
        toast = Toast.makeText(this, message, Toast.LENGTH_SHORT).also { it.show() }
    }

    override fun onResume() { super.onResume(); if (::status.isInitialized) refresh() }
    override fun onDestroy() { handler.removeCallbacksAndMessages(null); super.onDestroy() }
    private fun refresh() {
        val a11y = if (BridgeState.service != null) "روشن" else "خاموش"
        val consent = if (BridgeState.consent.active())
            "فعال (${SnapshotTestUx.persianDigits(BridgeState.consent.remainingSeconds().toInt())} ثانیه)" else "غیرفعال"
        status.text = "Accessibility: $a11y\nرضایت: $consent\nآخرین نتیجه: ${BridgeState.lastResult.lineSequence().firstOrNull() ?: ""}"
    }
}
