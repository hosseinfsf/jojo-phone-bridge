package ir.nixo.jojophonebridge

import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

object BrowserAllowlist {
    val packages = setOf(
        "com.android.chrome", "com.chrome.beta", "com.chrome.dev",
        "org.mozilla.firefox", "org.mozilla.firefox_beta",
        "com.microsoft.emmx", "com.brave.browser",
        "com.sec.android.app.sbrowser", "com.opera.browser",
        "com.duckduckgo.mobile.android"
    )
    fun allows(pkg: String?) = pkg != null && pkg in packages
}

class ConsentSession(private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile var expiresAt: Long = 0L; private set
    fun grant(minutes: Long = 15) { require(minutes in 1..60); expiresAt = clock() + minutes * 60_000L }
    fun revoke() { expiresAt = 0L }
    fun active() = clock() < expiresAt
    fun remainingSeconds() = maxOf(0L, (expiresAt - clock()) / 1000L)
}

sealed class BridgeCommand {
    data class Tap(val x: Int, val y: Int) : BridgeCommand()
    data class TapText(val text: String) : BridgeCommand()
    data class TypeText(val text: String) : BridgeCommand()
    data class Scroll(val forward: Boolean) : BridgeCommand()
    object Snapshot : BridgeCommand()
    object Back : BridgeCommand()
}

object CommandParser {
    // Wire format: tap:x:y | tapText:<text> | type:<text> | scroll:forward|backward | snapshot | back
    fun parse(raw: String): BridgeCommand? {
        val s = raw.trim(); if (s.isEmpty() || s.length > 2000) return null
        return when {
            s == "snapshot" -> BridgeCommand.Snapshot
            s == "back" -> BridgeCommand.Back
            s == "scroll:forward" -> BridgeCommand.Scroll(true)
            s == "scroll:backward" -> BridgeCommand.Scroll(false)
            s.startsWith("tapText:") -> s.removePrefix("tapText:").takeIf { it.isNotBlank() }?.let { BridgeCommand.TapText(it) }
            s.startsWith("type:") -> BridgeCommand.TypeText(s.removePrefix("type:"))
            s.startsWith("tap:") -> {
                val p = s.split(":"); if (p.size != 3) null else {
                    val x = p[1].toIntOrNull(); val y = p[2].toIntOrNull()
                    if (x == null || y == null || x !in 0..10000 || y !in 0..10000) null else BridgeCommand.Tap(x, y)
                }
            }
            else -> null
        }
    }
}

/**
 * Local Snapshot test UX. The button lives in this app, so executing immediately
 * always sees this app in the foreground and fails with error:not_a_browser.
 * Instead: open Chrome first, wait [DELAY_SECONDS] with a Persian countdown,
 * then execute while Chrome is in the foreground.
 */
object SnapshotTestUx {
    const val DELAY_SECONDS = 5
    /** Tried in order; every entry must stay inside [BrowserAllowlist]. */
    val chromePackages = listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev")
    fun countdownSequence(): List<Int> = (DELAY_SECONDS downTo 1).toList()
    fun persianDigits(n: Int): String = n.toString().map { c ->
        if (c in '0'..'9') '۰' + (c - '0') else c
    }.joinToString("")
    fun countdownText(secondsRemaining: Int): String =
        "کروم باز شد؛ Snapshot تا ${persianDigits(secondsRemaining.coerceIn(0, DELAY_SECONDS))} ثانیه دیگر اجرا می‌شود…"
    fun buttonText(secondsRemaining: Int? = null): String =
        if (secondsRemaining == null) "Snapshot مرورگر (باز کردن کروم + ۵ ثانیه)"
        else "در حال اجرا تا ${persianDigits(secondsRemaining.coerceIn(0, DELAY_SECONDS))} ثانیه دیگر…"
    /** Persian, actionable rendering of a raw execute() result for the test screen. */
    fun resultText(raw: String): String = when {
        raw.startsWith("snapshot:") -> "✅ Snapshot انجام شد:\n" + raw.removePrefix("snapshot:").trim()
        raw == "error:not_a_browser" -> "مرورگر جلو نبود؛ دوباره دکمه Snapshot را بزنید تا کروم باز شود و بعد از ۵ ثانیه اجرا شود."
        raw == "error:consent_inactive" -> "اول دکمه «رضایت ۱۵ دقیقه‌ای و شروع» را بزنید، بعد Snapshot."
        raw == "error:accessibility_off" -> "Accessibility خاموش است؛ اول آن را برای Jojo Phone Bridge فعال کنید."
        raw == "error:no_window" -> "پنجره فعالی پیدا نشد؛ کروم را باز کنید و دوباره Snapshot بزنید."
        else -> "نتیجه: $raw"
    }
}

/** Pairing: phone shows a 6-digit code for 5 minutes; relay exchanges it once for a device secret. */
class PairingCode(private val clock: () -> Long = System::currentTimeMillis) {
    private var hash: ByteArray? = null
    private var expiresAt = 0L
    fun issue(): String {
        val code = (100000 + SecureRandom().nextInt(900000)).toString()
        hash = sha256(code); expiresAt = clock() + 5 * 60_000L; return code
    }
    fun consume(code: String): Boolean {
        val ok = hash != null && clock() < expiresAt && MessageDigest.isEqual(hash, sha256(code))
        if (ok) { hash = null; expiresAt = 0L }
        return ok
    }
    private fun sha256(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
}

/** Every command envelope: nonce|expiryEpochMs|command  +  HMAC-SHA256(secret, envelope) hex. */
class CommandAuthenticator(private val secret: ByteArray, private val clock: () -> Long = System::currentTimeMillis) {
    private val seenNonces = LinkedHashSet<String>()
    fun verify(envelope: String, signatureHex: String): BridgeCommand? {
        val parts = envelope.split("|", limit = 3); if (parts.size != 3) return null
        val (nonce, expiry, command) = parts
        if (nonce.length !in 8..64 || nonce in seenNonces) return null
        val exp = expiry.toLongOrNull() ?: return null
        if (exp < clock() || exp > clock() + 120_000L) return null
        val expected = hmac(envelope)
        val given = runCatching { signatureHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray() }.getOrNull() ?: return null
        if (!MessageDigest.isEqual(expected, given)) return null
        seenNonces.add(nonce); if (seenNonces.size > 512) seenNonces.remove(seenNonces.first())
        return CommandParser.parse(command)
    }
    fun sign(envelope: String): String = hmac(envelope).joinToString("") { "%02x".format(it) }
    private fun hmac(s: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(s.toByteArray())
    }
}
