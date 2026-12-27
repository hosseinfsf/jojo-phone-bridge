# Jojo Phone Bridge (MVP)

Android side app so Jojo can act in the phone browser — **browser only**, with explicit consent.

## Safety model
- Accessibility service is restricted by `packageNames` to browsers (Chrome/Firefox/Edge/Brave/Samsung/Opera/DuckDuckGo), and every command re-checks the foreground package.
- No command runs without explicit in-app consent; consent lasts 15 minutes, shows a foreground notification with a Stop action, and auto-expires.
- Password fields are blocked for typing and redacted in snapshots.
- No screen recording, no keylogging, no event logging; the accessibility tree is read only on an explicit snapshot command.
- No overlay, SMS, contacts, location, or storage permissions. `allowBackup=false`, cleartext traffic disabled.

## Commands
`tap:x:y`, `tapText:<text>`, `type:<text>`, `scroll:forward|backward`, `snapshot`, `back`
(local test buttons in the app exercise these on the open browser).

## Secure pairing design (relay not yet deployed)
1. Phone shows a 6-digit pairing code, valid 5 minutes, single use, stored only as SHA-256.
2. Relay (WSS only, outbound from phone — no listening port on the phone) exchanges the code once for a random device secret.
3. Secret is stored encrypted with an Android Keystore AES-GCM key (`SecretStore`).
4. Each command envelope `nonce|expiryEpochMs|command` is HMAC-SHA256 signed; phone rejects bad signatures, expired envelopes (>2 min window), and replayed nonces (`CommandAuthenticator`, unit-tested).
5. Consent gate applies after authentication: even a valid signed command is refused when consent is inactive.

## Build
CI copy is in `ci/android.yml` — copy it to `.github/workflows/android.yml` in GitHub web UI
(Muse cannot push workflow files), then Actions → Run workflow → download `jojo-phone-bridge-debug` APK.

Install: open APK → enable Accessibility for Jojo Phone Bridge → grant 15-minute consent →
tap **Snapshot**. The button opens Chrome itself, counts down ۵→۱ (button, toast and the
foreground notification), executes after 5 seconds while Chrome is in front, then returns
to the app showing the visible browser text. Executing immediately from inside the app
would always fail with `error:not_a_browser`, because this app — not a browser — is the
foreground window. Stop from app or notification (Stop also cancels a pending countdown).

## Status
MVP: local commands + pairing/auth core. Relay server and Muse-side connector are the next phase;
do not treat this as remote control until the relay is deployed and tested end to end.
