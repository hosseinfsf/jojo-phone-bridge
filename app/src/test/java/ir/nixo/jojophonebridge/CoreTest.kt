package ir.nixo.jojophonebridge

import org.junit.Assert.*
import org.junit.Test

class CoreTest {
    @Test fun browserOnly() {
        assertTrue(BrowserAllowlist.allows("com.android.chrome"))
        assertFalse(BrowserAllowlist.allows("org.telegram.messenger"))
        assertFalse(BrowserAllowlist.allows(null))
    }
    @Test fun consentExpiresAndRevokes() {
        var now = 1_000L; val c = ConsentSession { now }
        assertFalse(c.active()); c.grant(15); assertTrue(c.active())
        now += 16 * 60_000L; assertFalse(c.active())
        c.grant(15); c.revoke(); assertFalse(c.active())
    }
    @Test fun consentOptions15m1h4h() {
        assertEquals(listOf(15L, 60L, 240L), ConsentSession.OPTIONS_MINUTES)
        var now = 0L; val c = ConsentSession { now }
        c.grant(60); now += 59 * 60_000L; assertTrue(c.active())
        now += 2 * 60_000L; assertFalse(c.active())
        c.grant(240); now += 239 * 60_000L; assertTrue(c.active())
        assertEquals(60L, c.remainingSeconds())
        // Only the three UI durations are grantable.
        assertThrows(IllegalArgumentException::class.java) { c.grant(30) }
        assertThrows(IllegalArgumentException::class.java) { c.grant(24 * 60) }
        assertEquals("۱۵ دقیقه", SnapshotTestUx.consentLabel(15))
        assertEquals("۱ ساعت", SnapshotTestUx.consentLabel(60))
        assertEquals("۴ ساعت", SnapshotTestUx.consentLabel(240))
        assertEquals("۱۴:۳۲", SnapshotTestUx.durationText(14 * 60 + 32))
        assertEquals("۳:۵۹:۰۵", SnapshotTestUx.durationText(3 * 3600 + 59 * 60 + 5))
        assertEquals("۰۰:۰۰", SnapshotTestUx.durationText(-5))
    }
    @Test fun parser() {
        assertEquals(BridgeCommand.Tap(10, 20), CommandParser.parse("tap:10:20"))
        assertEquals(BridgeCommand.TypeText("سلام"), CommandParser.parse("type:سلام"))
        assertEquals(BridgeCommand.Scroll(true), CommandParser.parse("scroll:forward"))
        assertNull(CommandParser.parse("tap:-1:2")); assertNull(CommandParser.parse("shell:rm"))
        assertEquals(BridgeCommand.OpenChrome, CommandParser.parse("openChrome"))
        assertEquals(BridgeCommand.OpenUrl("https://example.com/a?b=1"),
            CommandParser.parse("openUrl:https://example.com/a?b=1"))
        assertNull(CommandParser.parse("openUrl:http://example.com/"))
        assertNull(CommandParser.parse("openUrl:https://user:pass@example.com/"))
        assertNull(CommandParser.parse("openUrl:javascript:alert(1)"))
        assertNull(CommandParser.parse("openUrl:https://localhost/"))
    }
    @Test fun snapshotTestOpensChromeAndCountsDownInPersian() {
        assertEquals(5, SnapshotTestUx.DELAY_SECONDS)
        assertEquals(listOf(5, 4, 3, 2, 1), SnapshotTestUx.countdownSequence())
        assertEquals("com.android.chrome", SnapshotTestUx.chromePackages.first())
        // Every Chrome variant we may launch must pass the browser-only gate,
        // otherwise the delayed snapshot would still fail as not_a_browser.
        SnapshotTestUx.chromePackages.forEach { assertTrue(BrowserAllowlist.allows(it)) }
        assertTrue(SnapshotTestUx.countdownText(5).contains("۵ ثانیه"))
        assertTrue(SnapshotTestUx.countdownText(1).contains("۱ ثانیه"))
        assertFalse(SnapshotTestUx.countdownText(5).contains("5"))
        assertEquals("۷۲۱", SnapshotTestUx.persianDigits(721))
        assertTrue(SnapshotTestUx.buttonText().contains("۵ ثانیه"))
        assertTrue(SnapshotTestUx.buttonText(3).contains("۳ ثانیه"))
    }
    @Test fun snapshotResultTextIsPersianAndActionable() {
        assertTrue(SnapshotTestUx.resultText("snapshot:\nExample Domain").startsWith("✅ Snapshot انجام شد"))
        assertTrue(SnapshotTestUx.resultText("snapshot:\nExample Domain").contains("Example Domain"))
        assertTrue(SnapshotTestUx.resultText("error:not_a_browser").contains("کروم باز شود"))
        assertTrue(SnapshotTestUx.resultText("error:consent_inactive").contains("رضایت"))
        assertTrue(SnapshotTestUx.resultText("error:accessibility_off").contains("Accessibility"))
    }
    @Test fun pairingSingleUse() {
        val p = PairingCode(); val code = p.issue()
        assertTrue(p.consume(code)); assertFalse(p.consume(code))
    }
    @Test fun relayProtocolUrlAndProofs() {
        assertTrue(RelayProtocol.validRelayUrl("wss://relay.example.com"))
        assertFalse(RelayProtocol.validRelayUrl("ws://relay.example.com"))
        assertFalse(RelayProtocol.validRelayUrl("wss://localhost"))
        assertEquals("wss://relay.example.com/ws/device",
            RelayProtocol.deviceEndpoint("https://relay.example.com/"))
        assertEquals("wss://relay.example.com/ws/device",
            RelayProtocol.deviceEndpoint("wss://relay.example.com/ws/device"))
        val secret = "device-secret".toByteArray()
        // Proofs must match the relay's HMAC inputs exactly (relay/server.mjs).
        assertEquals(RelayCrypto.sign(secret, "hello|dev1|abc"),
            RelayProtocol.helloProof(secret, "dev1", "abc"))
        assertEquals(RelayCrypto.sign(secret, "paired|dev1|abc"),
            RelayProtocol.pairedAckProof(secret, "dev1", "abc"))
        assertEquals(RelayCrypto.sign(secret, "result|cmd1|ok:back"),
            RelayProtocol.resultSignature(secret, "cmd1", "ok:back"))
        assertEquals(listOf(2L, 4L, 8L, 16L, 30L, 30L),
            (0..5).map { RelayProtocol.backoffSeconds(it) })
    }
    @Test fun remoteCommandNeedsSignatureAndConsent() {
        val secret = ByteArray(32) { it.toByte() }
        val env = "nonce-remote-1|${System.currentTimeMillis() + 60_000}|snapshot"
        val sig = RelayCrypto.sign(secret, env)
        BridgeState.consent.revoke()
        // Valid signature but no consent: refused before touching the browser.
        assertEquals("error:consent_inactive", BridgeState.executeRemote(secret, env, sig))
        // Forged signature: refused regardless of consent, with a precise error.
        val env2 = "nonce-remote-2|${System.currentTimeMillis() + 60_000}|snapshot"
        assertEquals("error:bad_signature",
            BridgeState.executeRemote(secret, env2, "00".repeat(32)))
        // A validly signed verb this APK does not know is NOT a bad signature.
        val env3 = "nonce-remote-3|${System.currentTimeMillis() + 60_000}|futureVerb"
        assertEquals("error:unknown_command",
            BridgeState.executeRemote(secret, env3, RelayCrypto.sign(secret, env3)))
    }
    @Test fun hmacReplayAndExpiry() {
        var now = 1_000_000L
        val auth = CommandAuthenticator("secret".toByteArray()) { now }
        val env = "nonce123|${now + 120_000}|snapshot"
        assertEquals(BridgeCommand.Snapshot, auth.verify(env, auth.sign(env)))
        assertEquals("replayed_nonce", auth.verifyDetailed(env, auth.sign(env)).second)
        val expired = "nonce456|${now - 60_000}|snapshot"
        assertEquals("expired_or_clock_skew", auth.verifyDetailed(expired, auth.sign(expired)).second)
        val forged = "nonce789|${now + 120_000}|back"
        assertEquals("bad_signature", auth.verifyDetailed(forged, "00".repeat(32)).second)
        // A forged envelope must not burn its nonce: the genuine one still works.
        assertEquals(BridgeCommand.Back, auth.verify(forged, auth.sign(forged)))
        // openChrome is a known verb in this APK and verifies cleanly.
        val chrome = "nonce-open-1|${now + 120_000}|openChrome"
        assertEquals(BridgeCommand.OpenChrome, auth.verify(chrome, auth.sign(chrome)))
    }
    @Test fun skewedPhoneClockUsesRelayOffset() {
        // Phone wall clock is 10 minutes behind the relay; without correction
        // every fresh envelope (expiry = relayNow+120s) looks far-future.
        val relayNow = 1_800_000_000_000L
        val phoneNow = relayNow - 10 * 60_000L
        val offset = RelayProtocol.serverClockOffsetMs(relayNow, phoneNow)
        assertEquals(10 * 60_000L, offset)
        val auth = CommandAuthenticator("secret".toByteArray()) { phoneNow + (offset ?: 0L) }
        val env = "nonce-skew-1|${relayNow + 120_000}|openChrome"
        assertEquals(BridgeCommand.OpenChrome, auth.verify(env, auth.sign(env)))
        // Absurd server times are refused instead of shifting the clock wildly.
        assertNull(RelayProtocol.serverClockOffsetMs(0L, phoneNow))
        assertNull(RelayProtocol.serverClockOffsetMs(phoneNow + 30L * 24 * 60 * 60_000L, phoneNow))
        assertTrue(RelayProtocol.capabilities.contains("openChrome"))
        assertTrue(RelayProtocol.capabilities.contains("openUrl"))
    }

    @Test fun browserLaunchRouteAvoidsSilentBackgroundBlock() {
        // Pre-Android-10: no BAL restriction.
        assertEquals(BrowserLaunchUx.Route.DIRECT, BrowserLaunchUx.route(28, false, false))
        // Overlay exemption granted: direct launch is allowed from background.
        assertEquals(BrowserLaunchUx.Route.DIRECT, BrowserLaunchUx.route(35, true, false))
        // No overlay but full-screen intent allowed: use the notification route.
        assertEquals(BrowserLaunchUx.Route.FULL_SCREEN_INTENT, BrowserLaunchUx.route(35, false, true))
        // Neither: try direct, then still post the full-screen notification.
        assertEquals(BrowserLaunchUx.Route.DIRECT_THEN_FULL_SCREEN, BrowserLaunchUx.route(35, false, false))
        // Blocked result renders Persian guidance naming both permissions.
        val text = SnapshotTestUx.resultText(BrowserLaunchUx.BLOCKED)
        assertTrue(text.contains("نمایش روی برنامه‌های دیگر"))
        assertTrue(text.contains("اعلان تمام‌صفحه"))
    }
}
