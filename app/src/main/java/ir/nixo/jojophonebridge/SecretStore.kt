package ir.nixo.jojophonebridge

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** Device secret encrypted with an Android Keystore AES-GCM key; never stored in plain text. */
class SecretStore(context: Context) {
    private val prefs = context.getSharedPreferences("bridge", Context.MODE_PRIVATE)
    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("jojo_bridge", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(KeyGenParameterSpec.Builder("jojo_bridge", KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        return gen.generateKey()
    }
    fun saveSecret(secret: ByteArray) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding"); cipher.init(Cipher.ENCRYPT_MODE, key())
        prefs.edit().putString("iv", Base64.encodeToString(cipher.iv, Base64.NO_WRAP))
            .putString("secret", Base64.encodeToString(cipher.doFinal(secret), Base64.NO_WRAP)).apply()
    }
    fun loadSecret(): ByteArray? {
        val iv = prefs.getString("iv", null) ?: return null
        val data = prefs.getString("secret", null) ?: return null
        return runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)))
            cipher.doFinal(Base64.decode(data, Base64.NO_WRAP))
        }.getOrNull()
    }
    // Non-secret pairing metadata (the secret itself stays Keystore-encrypted above).
    fun saveDeviceId(id: String) { prefs.edit().putString("deviceId", id).apply() }
    fun loadDeviceId(): String? = prefs.getString("deviceId", null)
    fun saveRelayUrl(url: String) { prefs.edit().putString("relayUrl", url).apply() }
    fun loadRelayUrl(): String? = prefs.getString("relayUrl", null)
    fun isPaired(): Boolean = loadDeviceId() != null && loadSecret() != null
    /** Stable non-secret id for pairing sessions: lets the relay return the
     * SAME 6-digit code (with its remaining time) after a reconnect instead
     * of minting a new one every time the socket drops. */
    fun pairingClientId(): String {
        prefs.getString("pairingClientId", null)?.let { return it }
        val id = java.util.UUID.randomUUID().toString()
        prefs.edit().putString("pairingClientId", id).apply()
        return id
    }
    /** Forget pairing (secret + device id); keep the relay URL for re-pairing. */
    fun clearPairing() {
        prefs.edit().remove("iv").remove("secret").remove("deviceId").apply()
    }
    fun clear() { prefs.edit().clear().apply() }
}
