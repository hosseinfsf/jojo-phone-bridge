package ir.nixo.jojophonebridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {
    private lateinit var status: TextView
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
        button("۱) فعال‌کردن Accessibility") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
        button("۲) رضایت ۱۵ دقیقه‌ای و شروع") {
            BridgeState.consent.grant(15)
            startForegroundService(Intent(this, BridgeForegroundService::class.java))
        }
        button("توقف فوری") {
            BridgeState.consent.revoke()
            stopService(Intent(this, BridgeForegroundService::class.java))
        }
        val code = text("")
        button("ساخت کد جفت‌سازی (۵ دقیقه)") { code.text = "کد جفت‌سازی: " + BridgeState.pairing.issue() }
        text("تست محلی روی مرورگر باز:")
        val input = EditText(this).apply { hint = "متن برای تایپ یا لمس" }; col.addView(input)
        button("Snapshot مرورگر") { status.text = BridgeState.execute(BridgeCommand.Snapshot) }
        button("لمس متن بالا") { status.text = BridgeState.execute(BridgeCommand.TapText(input.text.toString())) }
        button("تایپ متن بالا") { status.text = BridgeState.execute(BridgeCommand.TypeText(input.text.toString())) }
        button("اسکرول پایین") { status.text = BridgeState.execute(BridgeCommand.Scroll(true)) }
        button("اسکرول بالا") { status.text = BridgeState.execute(BridgeCommand.Scroll(false)) }
        setContentView(ScrollView(this).apply { addView(col) })
        refresh()
    }
    override fun onResume() { super.onResume(); if (::status.isInitialized) refresh() }
    private fun refresh() {
        val a11y = if (BridgeState.service != null) "روشن" else "خاموش"
        val consent = if (BridgeState.consent.active()) "فعال (${BridgeState.consent.remainingSeconds()} ثانیه)" else "غیرفعال"
        status.text = "Accessibility: $a11y\nرضایت: $consent\nآخرین نتیجه: ${BridgeState.lastResult}"
    }
}
