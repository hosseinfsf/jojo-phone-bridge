package ir.nixo.jojophonebridge

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Outbound-only WSS client to the relay (see relay/server.mjs).
 *
 * - Connects only while user consent is active; disconnects when it expires
 *   or the user taps Stop, and reconnects with backoff only inside consent.
 * - Pairing: asks the relay for a 6-digit code shown on screen; pairing
 *   completes only when the relay admin submits that code. The issued
 *   device secret is stored Keystore-encrypted and possession is proven
 *   (paired_ack) before the relay commits the pairing.
 * - Commands are HMAC-verified, then run through the same consent /
 *   accessibility / browser-only gates as local commands; results are
 *   signed back. Password fields stay blocked in the accessibility layer.
 */
object RelayClient {
    interface Listener {
        fun onStatus(status: String)
        /** [expiresInSeconds] is the code's remaining life; the same code is
         * re-delivered with a smaller value after a reconnect (stable code). */
        fun onPairingCode(code: String, expiresInSeconds: Long)
    }

    @Volatile var listener: Listener? = null

    private val http = OkHttpClient.Builder()
        .pingInterval(25, TimeUnit.SECONDS)
        .build()
    private val handler = Handler(Looper.getMainLooper())
    private val executor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "jojo-relay-commands").apply { isDaemon = true }
    }

    @Volatile private var socket: WebSocket? = null
    @Volatile private var shouldRun = false
    @Volatile private var relayUrl: String? = null
    @Volatile private var attempt = 0
    private var appContext: Context? = null

    private fun setStatus(status: String) {
        BridgeState.relayStatus = status
        handler.post { listener?.onStatus(status) }
    }

    /** Start (or restart) the relay connection. Consent must already be active. */
    fun start(context: Context, url: String) {
        appContext = context.applicationContext
        relayUrl = url.trim()
        shouldRun = true
        attempt = 0
        connect()
        scheduleConsentWatchdog()
    }

    fun stop() {
        shouldRun = false
        handler.removeCallbacksAndMessages(null)
        socket?.close(1000, "user_stop")
        socket = null
        setStatus("قطع")
    }

    fun isRunning(): Boolean = shouldRun

    /** Explicitly replace the current pairing code with a fresh one. Normal
     * reconnects keep the same code until it expires or is used. */
    fun requestNewPairingCode() {
        val ws = socket; val context = appContext
        if (ws == null || context == null || !shouldRun) {
            setStatus("اول اتصال relay را شروع کنید، بعد کد جدید بخواهید"); return
        }
        send(ws, JSONObject().put("type", "pair_start")
            .put("clientId", SecretStore(context).pairingClientId())
            .put("forceNew", true))
        setStatus("در حال ساخت کد جفت‌سازی جدید…")
    }

    private fun scheduleConsentWatchdog() {
        handler.postDelayed({
            if (!shouldRun) return@postDelayed
            if (!BridgeState.consent.active()) {
                stop()
                setStatus("قطع (رضایت تمام شد)")
            } else {
                scheduleConsentWatchdog()
            }
        }, 5_000L)
    }

    private fun connect() {
        val context = appContext ?: return
        val url = relayUrl ?: return
        if (!shouldRun) return
        if (!BridgeState.consent.active()) { setStatus("اول یکی از دکمه‌های رضایت را فعال کنید"); return }
        val endpoint = RelayProtocol.deviceEndpoint(url)
        if (!RelayProtocol.validRelayUrl(endpoint)) {
            setStatus("آدرس relay معتبر نیست؛ باید wss:// باشد")
            return
        }
        socket?.cancel()
        setStatus("در حال اتصال به relay…")
        val request = Request.Builder().url(endpoint).build()
        socket = http.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                handleMessage(context, webSocket, text)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (socket === webSocket) scheduleReconnect("خطای اتصال relay")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (socket === webSocket && shouldRun) scheduleReconnect("اتصال relay بسته شد")
            }
        })
    }

    private fun scheduleReconnect(reason: String) {
        if (!shouldRun) return
        if (!BridgeState.consent.active()) { stop(); setStatus("قطع (رضایت تمام شد)"); return }
        val delay = RelayProtocol.backoffSeconds(attempt++)
        setStatus("$reason؛ تلاش دوباره تا ${SnapshotTestUx.persianDigits(delay.toInt())} ثانیه دیگر")
        handler.postDelayed({ connect() }, delay * 1_000L)
    }

    private fun send(ws: WebSocket, obj: JSONObject) {
        ws.send(obj.toString())
    }

    private fun handleMessage(context: Context, ws: WebSocket, text: String) {
        val msg = runCatching { JSONObject(text) }.getOrNull() ?: return
        val store = SecretStore(context)
        when (msg.optString("type")) {
            "challenge" -> {
                BridgeState.updateServerClock(msg.optLong("serverTimeMs"))
                val challenge = msg.optString("nonce")
                val secret = store.loadSecret()
                val deviceId = store.loadDeviceId()
                if (secret != null && deviceId != null) {
                    send(ws, JSONObject()
                        .put("type", "hello")
                        .put("deviceId", deviceId)
                        .put("appVersion", RelayProtocol.APP_VERSION)
                        .put("capabilities", JSONArray(RelayProtocol.capabilities))
                        .put("proof", RelayProtocol.helloProof(secret, deviceId, challenge)))
                    setStatus("متصل؛ در حال احراز هویت…")
                } else {
                    send(ws, JSONObject().put("type", "pair_start")
                        .put("clientId", store.pairingClientId()))
                    setStatus("متصل؛ در حال ساخت کد جفت‌سازی…")
                }
                // Remember the challenge for a possible paired_ack on this socket.
                pendingChallenge = challenge
            }
            "pair_code" -> {
                val code = msg.optString("code")
                val expires = msg.optLong("expiresInSeconds", 300L)
                setStatus("کد جفت‌سازی آماده است؛ تا پایان شمارش معکوس همین کد ثابت می‌ماند")
                handler.post { listener?.onPairingCode(code, expires) }
            }
            "paired" -> {
                val deviceId = msg.optString("deviceId")
                val secret = runCatching {
                    Base64.decode(msg.optString("secret"), Base64.NO_WRAP)
                }.getOrNull()
                val challenge = pendingChallenge
                if (deviceId.isBlank() || secret == null || secret.size != 32 || challenge == null) {
                    setStatus("خطا در جفت‌سازی؛ دوباره تلاش کنید")
                    return
                }
                store.saveSecret(secret)
                store.saveDeviceId(deviceId)
                send(ws, JSONObject()
                    .put("type", "paired_ack")
                    .put("deviceId", deviceId)
                    .put("appVersion", RelayProtocol.APP_VERSION)
                    .put("capabilities", JSONArray(RelayProtocol.capabilities))
                    .put("proof", RelayProtocol.pairedAckProof(secret, deviceId, challenge)))
                setStatus("جفت‌سازی انجام شد؛ در حال تأیید نهایی…")
            }
            "hello_ok" -> {
                BridgeState.updateServerClock(msg.optLong("serverTimeMs"))
                attempt = 0
                setStatus("✅ متصل به relay — آماده فرمان (با رضایت فعال)")
            }
            "command" -> {
                // Refresh the offset right before expiry is judged.
                BridgeState.updateServerClock(msg.optLong("serverTimeMs"))
                val id = msg.optString("id")
                val envelope = msg.optString("envelope")
                val signature = msg.optString("signature")
                val secret = store.loadSecret() ?: return
                executor.execute {
                    val result = BridgeState.executeRemote(secret, envelope, signature)
                    send(ws, JSONObject()
                        .put("type", "result")
                        .put("id", id)
                        .put("result", result)
                        .put("signature", RelayProtocol.resultSignature(secret, id, result)))
                    handler.post { listener?.onStatus(BridgeState.relayStatus) }
                }
            }
            "error" -> {
                when (msg.optString("error")) {
                    "unknown_device", "bad_proof" -> {
                        // Relay no longer knows this pairing (revoked/restarted
                        // without persistence): forget it and pair again.
                        store.clearPairing()
                        setStatus("جفت‌سازی قبلی معتبر نیست؛ دوباره کد جفت‌سازی بسازید")
                        val old = socket; socket = null; old?.close(1000, "re_pair")
                        if (shouldRun) handler.postDelayed({ connect() }, 1_000L)
                    }
                    "rate_limited" -> setStatus("تلاش زیاد؛ یک دقیقه صبر کنید")
                    else -> setStatus("خطای relay: ${msg.optString("error")}")
                }
            }
        }
    }

    @Volatile private var pendingChallenge: String? = null
}
