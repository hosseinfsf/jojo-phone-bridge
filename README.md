# Jojo Phone Bridge

Android side app + secure relay so Jojo can act in the phone browser — **browser only**, with explicit consent.

## Safety model
- Accessibility service is restricted by `packageNames` to browsers (Chrome/Firefox/Edge/Brave/Samsung/Opera/DuckDuckGo), and every command re-checks the foreground package.
- No command runs without explicit in-app consent; consent lasts 15 minutes, 1 hour or 4 hours (user's choice, live countdown in the app), shows a foreground notification with a Stop action, and auto-expires. The relay connection itself only lives inside consent.
- Password fields are blocked for typing and redacted in snapshots.
- No screen recording, no keylogging, no event logging; the accessibility tree is read only on an explicit snapshot command.
- No SMS, contacts, location, or storage permissions. `SYSTEM_ALERT_WINDOW` is requested only as the Android background-activity-launch exemption so remote `openChrome` can bring Chrome forward — no overlay window is ever drawn; `USE_FULL_SCREEN_INTENT` is the fallback route. `allowBackup=false`, cleartext traffic disabled (relay is WSS-only).

## Commands
`tap:x:y`, `tapText:<text>`, `type:<text>`, `scroll:forward|backward`, `snapshot`, `back`, `openChrome`, `openUrl:<https-url>` (https only, no embedded credentials; these two open the browser, so they do not require one already in the foreground — consent + accessibility still apply)
(local test buttons in the app exercise these on the open browser; the same commands arrive remotely through the relay).

## Secure relay (`relay/`)
Full guide (Persian): [`relay/README-FA.md`](relay/README-FA.md). In short:
1. Phone dials **out** to the relay over WSS — no listening port on the phone.
2. Pairing: phone shows a 6-digit code (5 minutes, single use, live countdown). The code is stable for that phone until expiry/use — a reconnect re-delivers the same code with its remaining time; «کد جفت‌سازی جدید» explicitly replaces it. Only the relay admin token holder can complete pairing with it. The relay issues a random 32-byte device secret, stored Keystore-encrypted on the phone (`SecretStore`), and the phone proves possession before pairing commits.
3. Each command envelope `nonce|expiryEpochMs|command` is HMAC-SHA256 signed; the phone rejects bad signatures, expired envelopes (>2 min window), and replayed nonces (`CommandAuthenticator`, unit-tested). Results are HMAC-signed back.
4. Consent gate applies after authentication: even a valid signed command is refused when consent is inactive.
5. Device secrets at rest on the relay are AES-256-GCM encrypted (`RELAY_MASTER_KEY`); deploy-ready for Railway (root directory `relay`, Volume at `/data`).

Muse-side helper: `relay/tools/send-command.mjs` (`--pair`, `--status`, `--cleanup-stale [days]`, or a command; token via environment only). Stale-device cleanup (`POST /api/devices/cleanup`, admin only) removes only offline devices unseen past the threshold (default 30 days); online devices are never removed and `COMMAND_TOKEN` gets 403.

## Build
CI copy is in `ci/android.yml` — copy it to `.github/workflows/android.yml` in GitHub web UI
(Muse cannot push workflow files), then Actions → Run workflow → download `jojo-phone-bridge-debug` APK.

Install: open APK → enable Accessibility for Jojo Phone Bridge → grant consent (15m/1h/4h) →
tap **Snapshot**. The button opens Chrome itself, counts down ۵→۱ (button, toast and the
foreground notification), executes after 5 seconds while Chrome is in front, then returns
to the app showing the visible browser text. Executing immediately from inside the app
would always fail with `error:not_a_browser`, because this app — not a browser — is the
foreground window. Stop from app or notification (Stop also cancels a pending countdown and disconnects the relay).

Remote use: deploy the relay (see `relay/README-FA.md`), grant consent, enter the
`wss://…` relay address in the app, tap **اتصال به relay / جفت‌سازی**, and give Jojo the
6-digit code shown on the phone. After pairing, granting consent auto-connects.

## Tests
- Relay: `cd relay && npm install && npm test` (18 tests: stable pairing code, stale cleanup, HMAC round-trip, forged-result rejection, revoke, encrypted persistence).
- Android unit tests run in CI (`gradle testDebugUnitTest assembleDebug`).

## Status
Local commands verified on-device (real Chrome snapshot). Relay server + Android client
implemented and unit/integration tested; end-to-end remote control still needs the relay
deployed (Railway) and one live pairing + command test on the phone.

## 0.2.2: capability negotiation + relay-clock correction

`openChrome` sent to a pre-0.2.1 APK used to return the misleading
`error:bad_signature_or_expired` (its parser rejected the unknown verb after
the HMAC had verified). Now the phone reports `appVersion` + `capabilities`
on hello/paired_ack; the relay refuses unsupported verbs up front with
`409 unsupported_command_update_app` (legacy APKs are assumed to support only
snapshot/back/scroll/tap/tapText/type), and `/api/status` shows the connected
app's version/capabilities. The relay also sends `serverTimeMs` on
challenge/hello_ok/command and issues 120s envelopes; the phone judges expiry
on relay-corrected time, so a skewed phone wall clock no longer rejects fresh
commands. Phone-side rejection reasons are now precise: `bad_signature`,
`expired_or_clock_skew`, `replayed_nonce`, `unknown_command`.

## 0.2.3: openChrome background-launch fix

Remote `openChrome` returned `ok:open_chrome` yet Chrome never appeared:
Android 10+ silently blocks background activity launches from a service, and
`startActivity()` does not throw. Now the launch only reports ok after a
browser is verified in the foreground (polled via the accessibility tree).
Route: direct launch when the "display over other apps" exemption is granted,
otherwise a full-screen-intent notification (tap to open Chrome). If Chrome
still is not foreground, the result is
`error:open_blocked_background:need_overlay_or_fullscreen` and the app shows
Persian guidance with buttons to both permission settings; the status line
shows both permission states.

## 0.3.0: consent durations, stable pairing code, stale cleanup

Consent is now the user's choice of 15 minutes / 1 hour / 4 hours with a live
countdown in the app (only those three durations are grantable). The pairing
code no longer changes when the socket drops: it is keyed by the phone's
non-secret pairing clientId, re-delivered with its remaining time on
reconnect, shown with a countdown, and only replaced on expiry, use, or the
explicit «کد جفت‌سازی جدید» button. Relay gained admin-only
`POST /api/devices/cleanup` (+ `--cleanup-stale [days]` helper) to remove
offline devices unseen past a threshold (default 30 days); online devices are
never removed and the least-privilege `COMMAND_TOKEN` cannot call it.

## Support / Donate

If this project helps you, you can support its development with USDT:

- **USDT (TRC20):** `TUnJwizjDDfsFZcsjfHXedQDoVnhrJyHWU`
- **USDT (BEP20):** `0xfaD4c5F7751e404B395C92221305Df1CF794D370`

Please double-check the network before sending. Thank you!
