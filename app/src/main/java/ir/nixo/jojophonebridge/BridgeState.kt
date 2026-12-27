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

    @Synchronized
    fun authenticatorFor(secret: ByteArray): CommandAuthenticator {
        val key = MessageDigest.getInstance("SHA-256").digest(secret)
            .joinToString("") { "%02x".format(it) }
        val existing = authenticator
        if (existing == null || authenticatorKey != key) {
            val created = CommandAuthenticator(secret)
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
        val command = authenticatorFor(secret).verify(envelope, signature)
            ?: return "error:bad_signature_or_expired"
        return execute(command)
    }
}
