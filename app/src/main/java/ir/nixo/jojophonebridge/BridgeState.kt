package ir.nixo.jojophonebridge

import java.security.MessageDigest

object BridgeState {
    val consent = ConsentSession()
    val pairing = PairingCode()
    @Volatile var service: BrowserAccessibilityService? = null
    @Volatile var lastResult: String = "idle"
    @Volatile var relayStatus: String = "قطع"

    // One authenticator per device secret for the whole process lifetime, so
    // the replayed-nonce cache survives relay reconnects.
    private var authenticator: CommandAuthenticator? = null
    private var authenticatorKey: String? = null

    /** Relay-clock minus phone-clock, learned from challenge/hello_ok/command
     * serverTimeMs. Command expiry is judged on corrected time so a skewed
     * phone wall clock cannot reject fresh envelopes. */
    @Volatile var serverClockOffsetMs: Long = 0L
        private set

    fun updateServerClock(serverTimeMs: Long, localNowMs: Long = System.currentTimeMillis()): Boolean {
        val offset = RelayProtocol.serverClockOffsetMs(serverTimeMs, localNowMs) ?: return false
        serverClockOffsetMs = offset
        return true
    }

    @Synchronized
    fun authenticatorFor(secret: ByteArray): CommandAuthenticator {
        val key = MessageDigest.getInstance("SHA-256").digest(secret)
            .joinToString("") { "%02x".format(it) }
        val existing = authenticator
        if (existing == null || authenticatorKey != key) {
            val created = CommandAuthenticator(secret) { System.currentTimeMillis() + serverClockOffsetMs }
            authenticator = created
            authenticatorKey = key
            return created
        }
        return existing
    }

    fun execute(command: BridgeCommand): String {
        if (!consent.active()) return "error:consent_inactive"
        val svc = service ?: return "error:accessibility_off"
        val result = svc.execute(command)
        lastResult = result
        return result
    }

    /**
     * Remote path: verify HMAC envelope (signature, 2-minute expiry, nonce
     * replay) first, then the exact same consent/accessibility/browser gates
     * as local commands. Returns the raw result to sign back to the relay.
     */
    fun executeRemote(secret: ByteArray, envelope: String, signature: String): String {
        val (command, error) = authenticatorFor(secret).verifyDetailed(envelope, signature)
        if (command == null) return "error:${error ?: "bad_signature"}"
        return execute(command)
    }
}
