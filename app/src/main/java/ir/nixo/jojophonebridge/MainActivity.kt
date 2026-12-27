package ir.nixo.jojophonebridge

import android.Manifest
import android.app.NotificationManager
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
    private val ticker = Handler(Looper.getMainLooper())
    private var pairingCode: String? = null
    private var pairingExpiresAtMs = 0L
    private lateinit var codeView: TextView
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
        text("فقط مرورگر گوشی. بدون رضایت صریح شما هیچ دستوری اجرا نمی‌شود؛ مدت رضایت را خودتان انتخاب می‌کنید (۱۵ دقیقه، ۱ ساعت یا ۴ ساعت) و هر لحظه قابل توقف است. فیلد رمز عبور مسدود است.")
        status = text("")
        result = text("").apply { setTextIsSelectable(true) }
        button("۱) فعال‌کردن Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        text("برای اینکه جوجو از راه دور کروم را جلو بیاورد، اندروید یکی از این دو مجوز را می‌خواهد (بدون آن‌ها فرمان openChrome بی‌صدا مسدود می‌شود):")
        button("مجوز نمایش روی برنامه‌های دیگر (پیشنهادی)") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:$packageName")))
        }
        button("مجوز اعلان تمام‌صفحه") {
            if (Build.VERSION.SDK_INT >= 34) {
                startActivity(Intent(Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:$packageName")))
            } else {
                startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName))
            }
        }
        text("۲) رضایت و شروع — مدت را انتخاب کنید:", 18f)
        val consentRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        col.addView(consentRow)
        for (minutes in ConsentSession.OPTIONS_MINUTES) {
            consentRow.addView(Button(this).apply {
                text = SnapshotTestUx.consentLabel(minutes)
                layoutParams = LinearLayout.LayoutParams(0,
                    LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener { startConsent(minutes); refresh() }
            })
        }
        button("توقف فوری") {
            cancelSnapshotTest()
            RelayClient.stop()
            BridgeState.consent.revoke()
            stopService(Intent(this, BridgeForegroundService::class.java))
            result.text = "متوقف شد."
        }
        text("اتصال relay (کنترل از راه دور امن):", 18f)
        text("آدرس relay را وارد کنید، رضایت را فعال کنید و «اتصال / جفت‌سازی» را بزنید. اگر جفت نشده باشید کد ۶ رقمی همین‌جا نشان داده می‌شود؛ آن را به جوجو بدهید تا جفت‌سازی کامل شود. اتصال فقط در مدت رضایت برقرار می‌ماند.")
        val store = SecretStore(this)
        val relayInput = EditText(this).apply {
            hint = "wss://your-relay.up.railway.app"
            setText(store.loadRelayUrl() ?: "")
        }; col.addView(relayInput)
        codeView = text("", 28f).apply { setTextIsSelectable(true) }
        RelayClient.listener = object : RelayClient.Listener {
            override fun onStatus(statusText: String) { refresh() }
            override fun onPairingCode(newCode: String, expiresInSeconds: Long) {
                pairingCode = newCode
                pairingExpiresAtMs = System.currentTimeMillis() + expiresInSeconds * 1000L
                result.text = "این کد را به جوجو بدهید؛ تا پایان شمارش معکوس همین کد ثابت می‌ماند، حتی اگر اتصال قطع و وصل شود."
                refresh()
            }
        }
        button("۳) اتصال به relay / جفت‌سازی") {
            val url = relayInput.text.toString().trim()
            when {
                !BridgeState.consent.active() ->
                    result.text = "اول یکی از دکمه‌های رضایت (۱۵ دقیقه / ۱ ساعت / ۴ ساعت) را بزنید."
                !RelayProtocol.validRelayUrl(RelayProtocol.deviceEndpoint(url)) ->
                    result.text = "آدرس relay معتبر نیست؛ باید با wss:// شروع شود."
                else -> {
                    store.saveRelayUrl(url)
                    pairingCode = null; pairingExpiresAtMs = 0L; codeView.text = ""
                    RelayClient.start(this, url)
                    result.text = "در حال اتصال به relay…"
                }
            }
        }
        button("کد جفت‌سازی جدید") {
            RelayClient.requestNewPairingCode()
            result.text = "کد قبلی باطل و کد تازه ساخته می‌شود…"
        }
        button("قطع اتصال relay") {
            RelayClient.stop()
            result.text = "اتصال relay قطع شد."
        }
        button("حذف جفت‌سازی") {
            RelayClient.stop()
            store.clearPairing()
            pairingCode = null; pairingExpiresAtMs = 0L; codeView.text = ""
            result.text = "جفت‌سازی حذف شد؛ برای اتصال دوباره باید کد جدید بسازید."
        }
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

    private fun startConsent(minutes: Long) {
        BridgeState.consent.grant(minutes)
        startForegroundService(Intent(this, BridgeForegroundService::class.java))
        val store = SecretStore(this)
        val savedUrl = store.loadRelayUrl()
        val label = SnapshotTestUx.consentLabel(minutes)
        if (store.isPaired() && !savedUrl.isNullOrBlank()) {
            RelayClient.start(this, savedUrl)
            result.text = "رضایت $label فعال شد؛ اتصال relay هم شروع شد."
        } else {
            result.text = "رضایت $label فعال شد. حالا دکمه Snapshot را بزنید؛ کروم خودش باز می‌شود."
        }
    }

    /** 1s UI ticker: consent remaining + pairing-code countdown stay live. */
    private val tick = object : Runnable {
        override fun run() {
            if (::status.isInitialized) refresh()
            ticker.postDelayed(this, 1_000L)
        }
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

    override fun onResume() {
        super.onResume()
        if (::status.isInitialized) refresh()
        ticker.removeCallbacks(tick); ticker.postDelayed(tick, 1_000L)
    }
    override fun onPause() { ticker.removeCallbacks(tick); super.onPause() }
    override fun onDestroy() {
        ticker.removeCallbacks(tick)
        handler.removeCallbacksAndMessages(null)
        // Relay connection itself survives leaving the screen (consent-bound);
        // only detach the UI listener.
        RelayClient.listener = null
        super.onDestroy()
    }
    private fun refresh() {
        val a11y = if (BridgeState.service != null) "روشن" else "خاموش"
        val consent = if (BridgeState.consent.active())
            "فعال (${SnapshotTestUx.durationText(BridgeState.consent.remainingSeconds())} مانده)" else "غیرفعال"
        val paired = if (SecretStore(this).isPaired()) "جفت‌شده" else "جفت‌نشده"
        val overlay = if (Settings.canDrawOverlays(this)) "فعال" else "غیرفعال"
        val fsi = if (Build.VERSION.SDK_INT < 34 ||
            getSystemService(NotificationManager::class.java).canUseFullScreenIntent()) "فعال" else "غیرفعال"
        status.text = "Accessibility: $a11y\nرضایت: $consent\nrelay: ${BridgeState.relayStatus} ($paired)\nنمایش روی برنامه‌ها: $overlay — اعلان تمام‌صفحه: $fsi\nآخرین نتیجه: ${BridgeState.lastResult.lineSequence().firstOrNull() ?: ""}"
        if (::codeView.isInitialized) {
            val code = pairingCode
            val remainingMs = pairingExpiresAtMs - System.currentTimeMillis()
            codeView.text = when {
                code == null -> ""
                remainingMs <= 0 -> "کد جفت‌سازی منقضی شد؛ «کد جفت‌سازی جدید» را بزنید."
                else -> "کد جفت‌سازی: ${SnapshotTestUx.persianDigits(code.toIntOrNull() ?: 0)}\n" +
                    "اعتبار: ${SnapshotTestUx.durationText(remainingMs / 1000L)}"
            }
        }
    }
}
