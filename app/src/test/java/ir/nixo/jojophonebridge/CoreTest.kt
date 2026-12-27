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
    @Test fun parser() {
        assertEquals(BridgeCommand.Tap(10, 20), CommandParser.parse("tap:10:20"))
        assertEquals(BridgeCommand.TypeText("سلام"), CommandParser.parse("type:سلام"))
        assertEquals(BridgeCommand.Scroll(true), CommandParser.parse("scroll:forward"))
        assertNull(CommandParser.parse("tap:-1:2")); assertNull(CommandParser.parse("shell:rm"))
    }
    @Test fun pairingSingleUse() {
        val p = PairingCode(); val code = p.issue()
        assertTrue(p.consume(code)); assertFalse(p.consume(code))
    }
    @Test fun hmacReplayAndExpiry() {
        var now = 1_000_000L
        val auth = CommandAuthenticator("secret".toByteArray()) { now }
        val env = "nonce123|${now + 60_000}|snapshot"
        assertEquals(BridgeCommand.Snapshot, auth.verify(env, auth.sign(env)))
        assertNull(auth.verify(env, auth.sign(env))) // replay
        val expired = "nonce456|${now - 1}|snapshot"
        assertNull(auth.verify(expired, auth.sign(expired)))
        val forged = "nonce789|${now + 60_000}|back"
        assertNull(auth.verify(forged, "00".repeat(32)))
    }
}
