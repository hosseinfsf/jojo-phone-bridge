package ir.nixo.jojophonebridge

object BridgeState {
    val consent = ConsentSession()
    val pairing = PairingCode()
    @Volatile var service: BrowserAccessibilityService? = null
    @Volatile var lastResult: String = "idle"
    fun execute(command: BridgeCommand): String {
        if (!consent.active()) return "error:consent_inactive"
        val svc = service ?: return "error:accessibility_off"
        val result = svc.execute(command)
        lastResult = result
        return result
    }
}
