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
    companion object { val OPTIONS_MINUTES = listOf(15L, 60L, 240L) }
    @Volatile var expiresAt: Long = 0L; private set
    /** Only the durations the user can pick in the UI: 15m / 1h / 4h. */
    fun grant(minutes: Long = 15) {
        require(minutes in OPTIONS_MINUTES) { "consent must be 15, 60 or 240 minutes" }
        expiresAt = clock() + minutes * 60_000L
    }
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
    object OpenChrome : BridgeCommand()
    data class OpenUrl(val url: String) : BridgeCommand()
}

object CommandParser {
    // Wire format: tap:x:y | tapText:<text> | type:<text> | scroll:forward|backward | snapshot | back | openChrome | openUrl:<https-url>
    fun parse(raw: String): BridgeCommand? {
        val s = raw.trim(); if (s.isEmpty() || s.length > 2000) return null
        return when {
            s == "snapshot" -> BridgeCommand.Snapshot
            s == "back" -> BridgeCommand.Back
            s == "openChrome" -> BridgeCommand.OpenChrome
            s.startsWith("openUrl:") -> s.removePrefix("openUrl:").takeIf { validHttpsUrl(it) }?.let { BridgeCommand.OpenUrl(it) }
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
    /** Only https, real host, no embedded credentials (user:pass@), no spaces/controls. */
    fun validHttpsUrl(url: String): Boolean {
        if (!url.startsWith("https://") || url.length > 1500) return false
        if (url.any { it.isWhitespace() || it.isISOControl() }) return false
        val authority = url.removePrefix("https://").substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isEmpty() || '@' in authority) return false
        val host = authority.substringBefore(':')
        return host.contains('.') && host.all { it.isLetterOrDigit() || it in ".-" } &&
            !host.startsWith('.') && !host.endsWith('.')
    }
}

/**
 * Local Snapshot test UX. The button lives in this app, so executing immediately
 * always sees this app in the foreground and fails with error:not_a_browser.
 * Instead: open Chrome first, wait [DELAY_SECONDS] with a Persian countdown,
 * then execute while Chrome is in the foreground.
 */
/** How a remote openChrome/openUrl may bring a browser to the front.
 * Android 10+ silently blocks background activity launches (BAL) from a
 * service: startActivity() returns normally yet nothing appears — exactly
 * the "ok:open_chrome but Chrome never showed" failure. Exemptions that
 * work for this app: SYSTEM_ALERT_WINDOW ("display over other apps", we
 * draw no overlay; it only grants the BAL exemption) or a full-screen
 * intent notification (heads-up the user taps when the screen is on). */
object BrowserLaunchUx {
    enum class Route { DIRECT, FULL_SCREEN_INTENT, DIRECT_THEN_FULL_SCREEN }
    fun route(sdkInt: Int, canDrawOverlays: Boolean, canUseFullScreenIntent: Boolean): Route = when {
        sdkInt < 29 || canDrawOverlays -> Route.DIRECT
        canUseFullScreenIntent -> Route.FULL_SCREEN_INTENT
        else -> Route.DIRECT_THEN_FULL_SCREEN
    }
    const val BLOCKED = "error:open_blocked_background:need_overlay_or_fullscreen"
    fun guidanceFa(): String =
        "اندروید باز شدن کروم از پس‌زمینه را مسدود کرد. در برنامه Jojo Phone Bridge دکمه «مجوز نمایش روی برنامه‌های دیگر» را بزنید و فعالش کنید (هیچ پنجره‌ای روی صفحه نمی‌کشیم؛ فقط برای جلو آوردن کروم لازم است)، یا «اعلان تمام‌صفحه» را فعال کنید و روی اعلان بزنید."
}

object SnapshotTestUx {
    const val DELAY_SECONDS = 5
    /** Tried in order; every entry must stay inside [BrowserAllowlist]. */
    val chromePackages = listOf("com.android.chrome", "com.chrome.beta", "com.chrome.dev")
    fun countdownSequence(): List<Int> = (DELAY_SECONDS downTo 1).toList()
    fun persianDigits(n: Int): String = n.toString().map { c ->
        if (c in '0'..'9') '۰' + (c - '0') else c
    }.joinToString("")
    /** Human Persian duration for consent / pairing countdowns: ۳:۵۹:۰۵ یا ۱۴:۳۲. */
    fun durationText(totalSeconds: Long): String {
        val s = totalSeconds.coerceAtLeast(0L)
        val h = s / 3600; val m = (s % 3600) / 60; val sec = s % 60
        fun two(n: Long) = persianDigits(n.toInt()).padStart(2, '۰')
        return if (h > 0) "${persianDigits(h.toInt())}:${two(m)}:${two(sec)}"
        else "${two(m)}:${two(sec)}"
    }
    fun consentLabel(minutes: Long): String = when (minutes) {
        15L -> "۱۵ دقیقه"; 60L -> "۱ ساعت"; 240L -> "۴ ساعت"
        else -> "${persianDigits(minutes.toInt())} دقیقه"
    }
    fun countdownText(secondsRemaining: Int): String =
        "کروم باز شد؛ Snapshot تا ${persianDigits(secondsRemaining.coerceIn(0, DELAY_SECONDS))} ثانیه دیگر اجرا می‌شود…"
    fun buttonText(secondsRemaining: Int? = null): String =
        if (secondsRemaining == null) "Snapshot مرورگر (باز کردن کروم + ۵ ثانیه)"
        else "در حال اجرا تا ${persianDigits(secondsRemaining.coerceIn(0, DELAY_SECONDS))} ثانیه دیگر…"
    /** Persian, actionable rendering of a raw execute() result for the test screen. */
    fun resultText(raw: String): String = when {
        raw.startsWith("snapshot:") -> "✅ Snapshot انجام شد:\n" + raw.removePrefix("snapshot:").trim()
        raw == "error:not_a_browser" -> "مرورگر جلو نبود؛ دوباره دکمه Snapshot را بزنید تا کروم باز شود و بعد از ۵ ثانیه اجرا شود."
        raw == "error:consent_inactive" -> "اول یکی از دکمه‌های رضایت (۱۵ دقیقه / ۱ ساعت / ۴ ساعت) را بزنید، بعد Snapshot."
        raw == "error:accessibility_off" -> "Accessibility خاموش است؛ اول آن را برای Jojo Phone Bridge فعال کنید."
        raw.startsWith("error:open_blocked_background") -> BrowserLaunchUx.guidanceFa()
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

/** HMAC-SHA256 hex over UTF-8 text; shared by command envelopes and relay proofs. */
object RelayCrypto {
    fun sign(secret: ByteArray, message: String): String {
        val mac = Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(message.toByteArray()).joinToString("") { "%02x".format(it) }
    }
}

/**
 * Relay wire protocol (see relay/server.mjs). The phone only dials out over
 * WSS; pairing needs a 6-digit code shown on this screen plus the relay
 * admin token on the other side, so a stolen code alone pairs nothing.
 */
object RelayProtocol {
    const val APP_VERSION = "0.3.0"
    /** Command verbs this APK actually understands; sent on hello so the relay
     * can refuse newer commands to an old APK instead of letting its parser
     * reject them as a misleading bad_signature_or_expired. */
    val capabilities = listOf(
        "snapshot", "back", "scroll", "tap", "tapText", "type", "openChrome", "openUrl"
    )
    /** Offset to add to the phone clock to estimate relay time. A phone with a
     * skewed wall clock otherwise rejects every fresh envelope as expired.
     * The relay is reached over TLS and is the command signer, so its clock is
     * the reference; absurd values are still refused. */
    fun serverClockOffsetMs(serverTimeMs: Long, localNowMs: Long): Long? {
        if (serverTimeMs <= 0L) return null
        val offset = serverTimeMs - localNowMs
        return offset.takeIf { it in -7L * 24 * 60 * 60_000L..7L * 24 * 60 * 60_000L }
    }
    /** Only wss:// (TLS) relays; cleartext is refused even before Android's own block. */
    fun validRelayUrl(url: String): Boolean {
        val u = url.trim()
        return u.startsWith("wss://") && u.length > 10 && !u.contains(' ') &&
            u.removePrefix("wss://").substringBefore('/').contains('.')
    }
    /** ws endpoint for a relay base URL the user pastes (https or wss, with or without path). */
    fun deviceEndpoint(url: String): String {
        var u = url.trim().removeSuffix("/")
        if (u.startsWith("https://")) u = "wss://" + u.removePrefix("https://")
        if (!u.endsWith("/ws/device")) u += "/ws/device"
        return u
    }
    fun helloProof(secret: ByteArray, deviceId: String, challenge: String) =
        RelayCrypto.sign(secret, "hello|$deviceId|$challenge")
    fun pairedAckProof(secret: ByteArray, deviceId: String, challenge: String) =
        RelayCrypto.sign(secret, "paired|$deviceId|$challenge")
    fun resultSignature(secret: ByteArray, commandId: String, result: String) =
        RelayCrypto.sign(secret, "result|$commandId|$result")
    /** Reconnect backoff: 2,4,8,16,30,30… seconds. */
    fun backoffSeconds(attempt: Int): Long =
        minOf(30L, 2L shl attempt.coerceIn(0, 4))
}

/** Every command envelope: nonce|expiryEpochMs|command  +  HMAC-SHA256(secret, envelope) hex.
 * [clock] should already be corrected toward relay time (see
 * RelayProtocol.serverClockOffsetMs); expiry is judged against it. */
class CommandAuthenticator(private val secret: ByteArray, private val clock: () -> Long = System::currentTimeMillis) {
    private val seenNonces = LinkedHashSet<String>()

    /** Returns the command, or null plus a precise machine-readable reason:
     * bad_signature | expired_or_clock_skew | replayed_nonce | unknown_command.
     * (Previously an unknown verb from a newer relay — e.g. openChrome sent to
     * a pre-0.2.1 APK — was reported as bad_signature_or_expired.) */
    @Synchronized
    fun verifyDetailed(envelope: String, signatureHex: String): Pair<BridgeCommand?, String?> {
        val parts = envelope.split("|", limit = 3)
        if (parts.size != 3) return null to "bad_signature"
        val (nonce, expiry, command) = parts
        val exp = expiry.toLongOrNull()
        if (nonce.length !in 8..64 || exp == null || command.isEmpty()) return null to "bad_signature"
        // Signature first: never leak expiry/replay state for forged envelopes,
        // and never burn a nonce on one.
        val given = decodeHex(signatureHex) ?: return null to "bad_signature"
        if (!MessageDigest.isEqual(hmac(envelope), given)) return null to "bad_signature"
        val now = clock()
        // Relay issues expiry = issue+120s. Allow 5s transit/clock jitter past
        // expiry and 30s of residual offset error on the future side.
        if (exp < now - 5_000L || exp > now + 150_000L) return null to "expired_or_clock_skew"
        if (nonce in seenNonces) return null to "replayed_nonce"
        seenNonces.add(nonce); if (seenNonces.size > 512) seenNonces.remove(seenNonces.first())
        val parsed = CommandParser.parse(command) ?: return null to "unknown_command"
        return parsed to null
    }

    fun verify(envelope: String, signatureHex: String): BridgeCommand? =
        verifyDetailed(envelope, signatureHex).first

    private fun decodeHex(s: String): ByteArray? {
        if (s.length != 64 || s.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' }) return null
        return ByteArray(32) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }
    fun sign(envelope: String): String = RelayCrypto.sign(secret, envelope)
    private fun hmac(s: String): ByteArray {
        val mac = Mac.getInstance("HmacSHA256"); mac.init(SecretKeySpec(secret, "HmacSHA256"))
        return mac.doFinal(s.toByteArray())
    }
}
