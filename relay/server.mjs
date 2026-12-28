// Jojo Phone Bridge relay.
//
// Trust model:
// - The phone only ever dials OUT to this relay over WSS (TLS terminated by
//   the host, e.g. Railway). No listening port on the phone.
// - Pairing: phone asks for a 6-digit code (5 min, single use). The code is
//   STABLE for that phone (keyed by its non-secret pairing clientId) until
//   it expires, is used, or the user explicitly asks for a new one — a
//   socket drop/reconnect re-delivers the same code with its remaining
//   time instead of minting a different one. The user
//   reads it from the phone screen, and only an ADMIN_TOKEN holder can
//   complete pairing with that code. The relay then issues a random
//   32-byte device secret; the phone stores it encrypted (Android Keystore)
//   and proves possession before the pairing is committed.
// - Every command is an envelope `nonce|expiryEpochMs|command` signed with
//   HMAC-SHA256(deviceSecret). The phone rejects bad signatures, expired
//   envelopes (>2 min), replayed nonces, and anything while user consent
//   is inactive or a non-browser app is in the foreground.
// - Results are signed back: HMAC(deviceSecret, `result|id|result`).
// - Two caller roles: ADMIN_TOKEN (pair/revoke/status/command) and the
//   optional least-privilege COMMAND_TOKEN (status + command only, never
//   pair/revoke). Muse's vault holds only COMMAND_TOKEN, so a leak there
//   cannot pair a new device or revoke one, and rotating it never touches
//   pairing. COMMAND_ALLOW optionally restricts command verbs.
// - Device secrets at rest are AES-256-GCM encrypted with RELAY_MASTER_KEY.
//   Without DB_PATH + RELAY_MASTER_KEY the relay is in-memory only and a
//   restart requires re-pairing (safe default, never plaintext on disk).
//
// The relay never logs pairing codes, secrets, commands, or results.

import http from "node:http";
import crypto from "node:crypto";
import fs from "node:fs";
import path from "node:path";
import { WebSocketServer } from "ws";

const COMMAND_RE = /^(snapshot|back|openChrome|openUrl:https:\/\/[^\s]+|scroll:(forward|backward)|tap:\d{1,5}:\d{1,5}|tapText:.+|type:.*)$/s;
// Verbs an APK that predates capability negotiation understands. Sending it a
// newer verb (openChrome/openUrl) used to surface as the misleading phone
// error bad_signature_or_expired, because its parser rejected the command
// after the HMAC had already verified.
export const LEGACY_CAPABILITIES = ["snapshot", "back", "scroll", "tap", "tapText", "type"];
export const ALL_CAPABILITIES = [...LEGACY_CAPABILITIES, "openChrome", "openUrl"];

export function sanitizeCapabilities(input) {
  if (!Array.isArray(input)) return [...LEGACY_CAPABILITIES];
  const caps = [...new Set(input.filter((v) => ALL_CAPABILITIES.includes(v)))];
  return caps.length ? caps : [...LEGACY_CAPABILITIES];
}

function sanitizeAppVersion(input) {
  return typeof input === "string" && /^[\w.+-]{1,32}$/.test(input) ? input : null;
}

export function validCommand(command) {
  if (typeof command !== "string" || command.length === 0 || command.length > 2000) return false;
  if (!COMMAND_RE.test(command)) return false;
  if (command.startsWith("tap:")) {
    const [, x, y] = command.split(":").map(Number);
    if (!(x >= 0 && x <= 10000 && y >= 0 && y <= 10000)) return false;
  }
  if (command.startsWith("tapText:") && command.slice(8).trim() === "") return false;
  if (command.startsWith("openUrl:")) {
    let u; try { u = new URL(command.slice(8)); } catch { return false; }
    if (u.protocol !== "https:" || !u.hostname.includes(".") || u.username || u.password) return false;
  }
  return true;
}

export function hmacHex(secret, message) {
  return crypto.createHmac("sha256", secret).update(message, "utf8").digest("hex");
}

function timingSafeEqualStr(a, b) {
  const ba = Buffer.from(String(a));
  const bb = Buffer.from(String(b));
  if (ba.length !== bb.length) return false;
  return crypto.timingSafeEqual(ba, bb);
}

function parseMasterKey(raw) {
  if (!raw) return null;
  if (/^[0-9a-fA-F]{64}$/.test(raw)) return Buffer.from(raw, "hex");
  const buf = Buffer.from(raw, "base64");
  if (buf.length === 32) return buf;
  throw new Error("RELAY_MASTER_KEY must be 32 bytes (64 hex chars or base64)");
}

export function createRelay(options = {}) {
  const adminToken = options.adminToken ?? process.env.ADMIN_TOKEN ?? "";
  if (adminToken.length < 16) throw new Error("ADMIN_TOKEN must be set (>=16 chars)");
  const commandToken = options.commandToken ?? process.env.COMMAND_TOKEN ?? "";
  if (commandToken && timingSafeEqualStr(commandToken, adminToken)) {
    throw new Error("COMMAND_TOKEN must differ from ADMIN_TOKEN");
  }
  if (commandToken && commandToken.length < 32) throw new Error("COMMAND_TOKEN must be >=32 chars");
  const commandAllow = new Set(
    (options.commandAllow ?? process.env.COMMAND_ALLOW ?? "snapshot,back,scroll,tap,tapText,type,openChrome,openUrl")
      .split(",").map((v) => v.trim()).filter(Boolean),
  );
  const commandRateLimit = options.commandRateLimit ?? 120; // per minute, command role
  const commandLog = [];
  const masterKey = parseMasterKey(options.masterKey ?? process.env.RELAY_MASTER_KEY);
  const dbPath = options.dbPath ?? process.env.DB_PATH ?? "";
  if (dbPath && !masterKey) throw new Error("DB_PATH requires RELAY_MASTER_KEY (secrets are never stored in plaintext)");
  const commandTimeoutMs = options.commandTimeoutMs ?? 20_000;
  const now = options.now ?? Date.now;

  /** deviceId -> { secret: Buffer, createdAt, lastSeenAt, ws: WebSocket|null } */
  const devices = new Map();
  /** codeHash -> { ws, code, clientId, expiresAt, attempts } (code kept in
   * memory only so the same code can be re-delivered on reconnect) */
  const pairingSessions = new Map();
  /** pairing clientId -> codeHash, for stable-code lookup */
  const pairingByClient = new Map();
  /** deviceId -> { secret, ws, expiresAt } awaiting phone ack */
  const pendingPairings = new Map();
  /** commandId -> { resolve, reject, timer, deviceId } */
  const pendingCommands = new Map();
  /** ip -> [timestamps] for pair_start rate limiting */
  const pairStartLog = new Map();

  // ---- encrypted persistence -------------------------------------------------
  function persist() {
    if (!dbPath) return;
    try { persistInner(); }
    catch (err) { console.error(`persist failed (pairings kept in memory): ${err.message}`); }
  }

  function persistInner() {
    const plain = JSON.stringify([...devices.entries()].map(([id, d]) => ({
      id, secret: d.secret.toString("base64"), createdAt: d.createdAt, lastSeenAt: d.lastSeenAt,
      appVersion: d.appVersion ?? null, capabilities: d.capabilities ?? LEGACY_CAPABILITIES,
    })));
    const iv = crypto.randomBytes(12);
    const cipher = crypto.createCipheriv("aes-256-gcm", masterKey, iv);
    const data = Buffer.concat([cipher.update(plain, "utf8"), cipher.final()]);
    const blob = JSON.stringify({
      v: 1, iv: iv.toString("base64"), tag: cipher.getAuthTag().toString("base64"),
      data: data.toString("base64"),
    });
    fs.mkdirSync(path.dirname(dbPath), { recursive: true });
    const tmp = `${dbPath}.tmp-${process.pid}`;
    fs.writeFileSync(tmp, blob, { mode: 0o600 });
    fs.renameSync(tmp, dbPath);
  }

  function load() {
    if (!dbPath || !fs.existsSync(dbPath)) return;
    try { loadInner(); }
    catch (err) {
      // A corrupt file or a rotated RELAY_MASTER_KEY used to crash-loop
      // every deploy. Quarantine the encrypted blob and start empty:
      // phones simply re-pair, and no plaintext ever touches disk.
      const quarantine = `${dbPath}.corrupt-${Date.now()}`;
      try { fs.renameSync(dbPath, quarantine); } catch { /* keep starting */ }
      console.error(`device DB unreadable (${err.message}); quarantined, starting empty`);
      devices.clear();
    }
  }

  function loadInner() {
    const blob = JSON.parse(fs.readFileSync(dbPath, "utf8"));
    const decipher = crypto.createDecipheriv("aes-256-gcm", masterKey, Buffer.from(blob.iv, "base64"));
    decipher.setAuthTag(Buffer.from(blob.tag, "base64"));
    const plain = Buffer.concat([decipher.update(Buffer.from(blob.data, "base64")), decipher.final()]).toString("utf8");
    for (const d of JSON.parse(plain)) {
      devices.set(d.id, {
        secret: Buffer.from(d.secret, "base64"), createdAt: d.createdAt, lastSeenAt: d.lastSeenAt,
        appVersion: sanitizeAppVersion(d.appVersion), capabilities: sanitizeCapabilities(d.capabilities), ws: null,
      });
    }
  }
  load();

  // ---- helpers ---------------------------------------------------------------
  // ws is null for a persisted device that has not reconnected since a relay
  // restart; `d.ws?.readyState === d.ws.OPEN` throws in that state.
  function isOpen(ws) { return !!ws && ws.readyState === ws.OPEN; }

  function send(ws, obj) {
    if (!isOpen(ws)) return;
    try { ws.send(JSON.stringify(obj)); } catch { /* socket died mid-send */ }
  }

  function callerRole(req) {
    const header = req.headers.authorization ?? "";
    if (!header.startsWith("Bearer ")) return null;
    const token = header.slice(7);
    if (timingSafeEqualStr(token, adminToken)) return "admin";
    if (commandToken && timingSafeEqualStr(token, commandToken)) return "command";
    return null;
  }

  function commandVerb(command) {
    if (typeof command !== "string") return "";
    const i = command.indexOf(":");
    return i === -1 ? command : command.slice(0, i);
  }

  function readBody(req) {
    return new Promise((resolve, reject) => {
      let size = 0;
      const chunks = [];
      let tooLarge = false;
      req.on("data", (c) => {
        size += c.length;
        if (size > 16_384) { tooLarge = true; chunks.length = 0; return; } // drain, don't destroy
        chunks.push(c);
      });
      req.on("end", () => {
        if (tooLarge) return reject(Object.assign(new Error("body_too_large"), { status: 413 }));
        try { resolve(chunks.length ? JSON.parse(Buffer.concat(chunks).toString("utf8")) : {}); }
        catch { reject(Object.assign(new Error("bad_json"), { status: 400 })); }
      });
      req.on("error", reject);
    });
  }

  function json(res, status, obj) {
    if (res.destroyed || res.writableEnded) return;
    try {
      res.writeHead(status, {
        "content-type": "application/json",
        "cache-control": "no-store",
        "x-content-type-options": "nosniff",
      });
      res.end(JSON.stringify(obj));
    } catch { /* client disconnected mid-response */ }
  }

  function onlineDevice(deviceId) {
    if (deviceId) {
      const d = devices.get(deviceId);
      return d && isOpen(d.ws) ? [deviceId, d] : null;
    }
    const online = [...devices.entries()].filter(([, d]) => isOpen(d.ws));
    return online.length === 1 ? online[0] : null;
  }

  async function sendCommand(deviceId, command) {
    if (!validCommand(command)) throw Object.assign(new Error("invalid_command"), { status: 400 });
    const found = onlineDevice(deviceId);
    if (!found) throw Object.assign(new Error(deviceId ? "device_offline" : "no_single_online_device"), { status: 409 });
    const [id, device] = found;
    const verb = commandVerb(command);
    const capabilities = device.capabilities ?? LEGACY_CAPABILITIES;
    if (!capabilities.includes(verb)) {
      throw Object.assign(new Error("unsupported_command_update_app"), {
        status: 409,
        details: { command: verb, appVersion: device.appVersion ?? null, capabilities },
      });
    }
    const commandId = crypto.randomUUID();
    const nonce = crypto.randomBytes(16).toString("hex");
    const issuedAt = now();
    // 120s window (was 60s): the phone judges expiry on relay-corrected time
    // learned from serverTimeMs, and the nonce cache still blocks replays.
    const envelope = `${nonce}|${issuedAt + 120_000}|${command}`;
    const signature = hmacHex(device.secret, envelope);
    const result = new Promise((resolve, reject) => {
      const timer = setTimeout(() => {
        pendingCommands.delete(commandId);
        reject(Object.assign(new Error("command_timeout"), { status: 504 }));
      }, commandTimeoutMs);
      pendingCommands.set(commandId, { resolve, reject, timer, deviceId: id });
    });
    send(device.ws, { type: "command", id: commandId, envelope, signature, serverTimeMs: issuedAt });
    return { deviceId: id, result: await result };
  }

  // ---- HTTP API ---------------------------------------------------------------
  const server = http.createServer(async (req, res) => {
    req.on("error", () => {});
    res.on("error", () => {});
    try {
      const url = new URL(req.url, "http://relay.local");
      if (req.method === "GET" && url.pathname === "/health") {
        return json(res, 200, { ok: true, service: "jojo-phone-bridge-relay" });
      }
      if (!url.pathname.startsWith("/api/")) return json(res, 404, { error: "not_found" });
      const role = callerRole(req);
      if (!role) return json(res, 401, { error: "unauthorized" });
      const commandRoleAllowed =
        (req.method === "GET" && url.pathname === "/api/status") ||
        (req.method === "POST" && url.pathname === "/api/command");
      if (role === "command" && !commandRoleAllowed) {
        return json(res, 403, { error: "forbidden_for_command_token" });
      }

      if (req.method === "GET" && url.pathname === "/api/status") {
        return json(res, 200, {
          devices: [...devices.entries()].map(([id, d]) => ({
            id, online: isOpen(d.ws), createdAt: d.createdAt, lastSeenAt: d.lastSeenAt,
            appVersion: d.appVersion ?? null, capabilities: d.capabilities ?? LEGACY_CAPABILITIES,
          })),
          pairingSessions: pairingSessions.size,
        });
      }

      if (req.method === "POST" && url.pathname === "/api/pair") {
        const { code } = await readBody(req);
        if (typeof code !== "string" || !/^\d{6}$/.test(code)) return json(res, 400, { error: "bad_code_format" });
        const codeHash = crypto.createHash("sha256").update(code).digest("hex");
        const session = pairingSessions.get(codeHash);
        if (!session || now() > session.expiresAt) {
          pairingSessions.delete(codeHash);
          return json(res, 404, { error: "code_not_found_or_expired" });
        }
        session.attempts += 1;
        if (session.attempts > 5) {
          pairingSessions.delete(codeHash);
          return json(res, 429, { error: "too_many_attempts" });
        }
        pairingSessions.delete(codeHash); // single use
        if (session.clientId && pairingByClient.get(session.clientId) === codeHash) {
          pairingByClient.delete(session.clientId);
        }
        const deviceId = crypto.randomUUID();
        const secret = crypto.randomBytes(32);
        pendingPairings.set(deviceId, { secret, ws: session.ws, expiresAt: now() + 30_000 });
        send(session.ws, { type: "paired", deviceId, secret: secret.toString("base64"), serverTimeMs: now() });
        return json(res, 200, { deviceId, status: "awaiting_phone_ack" });
      }

      if (req.method === "POST" && url.pathname === "/api/command") {
        const { command, deviceId } = await readBody(req);
        if (role === "command") {
          if (!commandAllow.has(commandVerb(command))) {
            return json(res, 403, { error: "command_not_allowed" });
          }
          const cutoff = now() - 60_000;
          while (commandLog.length && commandLog[0] < cutoff) commandLog.shift();
          if (commandLog.length >= commandRateLimit) {
            return json(res, 429, { error: "rate_limited" });
          }
          commandLog.push(now());
        }
        const out = await sendCommand(deviceId, command);
        return json(res, 200, out);
      }

      // Admin-only stale-device cleanup: remove OFFLINE devices whose
      // lastSeenAt is older than the threshold (default 30 days). Online
      // devices are never removed. COMMAND_TOKEN cannot reach this route
      // (role gate above), so Muse's vault token cannot delete pairings.
      if (req.method === "POST" && url.pathname === "/api/devices/cleanup") {
        const body = await readBody(req);
        const olderThanMs = body.olderThanMs === undefined ? 30 * 24 * 3600_000 : Number(body.olderThanMs);
        if (!Number.isFinite(olderThanMs) || olderThanMs < 0) {
          return json(res, 400, { error: "bad_older_than_ms" });
        }
        const cutoff = now() - olderThanMs;
        const removed = [];
        for (const [id, d] of devices) {
          if (!isOpen(d.ws) && (d.lastSeenAt ?? 0) <= cutoff) {
            devices.delete(id); removed.push(id);
          }
        }
        if (removed.length) persist();
        return json(res, 200, { removed, remaining: devices.size });
      }

      const revoke = url.pathname.match(/^\/api\/devices\/([\w-]+)$/);
      if (req.method === "DELETE" && revoke) {
        const device = devices.get(revoke[1]);
        if (!device) return json(res, 404, { error: "device_not_found" });
        device.ws?.close(4001, "revoked");
        devices.delete(revoke[1]);
        persist();
        return json(res, 200, { revoked: revoke[1] });
      }

      return json(res, 404, { error: "not_found" });
    } catch (err) {
      return json(res, err.status ?? 500, { error: err.message ?? "internal_error", ...(err.details ?? {}) });
    }
  });
  // Malformed request lines / aborted TLS handshakes must not crash us.
  server.on("clientError", (err, socket) => { try { socket.destroy(); } catch { /* gone */ } });

  // ---- WebSocket (phone side) --------------------------------------------------
  const wss = new WebSocketServer({ server, path: "/ws/device", maxPayload: 65_536 });

  wss.on("error", (err) => console.error(`websocket server error: ${err.message}`));
  wss.on("connection", (ws, req) => {
    ws.on("error", () => { /* abrupt disconnect; close handler cleans up */ });
    ws.isAlive = true;
    ws.on("pong", () => { ws.isAlive = true; });
    const challenge = crypto.randomBytes(16).toString("hex");
    ws.challenge = challenge;
    ws.deviceId = null;
    send(ws, { type: "challenge", nonce: challenge, serverTimeMs: now() });

    ws.on("message", (raw) => {
      try { handleMessage(raw); }
      catch (err) { console.error(`ws message handler error: ${err.message}`); }
    });

    function handleMessage(raw) {
      let msg;
      try { msg = JSON.parse(raw.toString("utf8")); } catch { return send(ws, { type: "error", error: "bad_json" }); }
      if (!msg || typeof msg.type !== "string") return send(ws, { type: "error", error: "bad_message" });

      if (msg.type === "pair_start") {
        const clientId = typeof msg.clientId === "string" && /^[\w-]{8,64}$/.test(msg.clientId)
          ? msg.clientId : null;
        // Stable code: same phone reconnecting (or re-tapping connect) gets
        // the SAME code back with its remaining time, unless it explicitly
        // asked for a new one (forceNew) or the old code expired.
        if (clientId && msg.forceNew !== true) {
          const existingHash = pairingByClient.get(clientId);
          const existing = existingHash ? pairingSessions.get(existingHash) : null;
          if (existing && now() < existing.expiresAt) {
            existing.ws = ws; // rebind: pairing completes to this socket
            return send(ws, {
              type: "pair_code", code: existing.code,
              expiresInSeconds: Math.max(1, Math.ceil((existing.expiresAt - now()) / 1000)),
              serverTimeMs: now(),
            });
          }
          if (existingHash) { pairingSessions.delete(existingHash); pairingByClient.delete(clientId); }
        }
        const ip = req.socket.remoteAddress ?? "unknown";
        const recent = (pairStartLog.get(ip) ?? []).filter((t) => now() - t < 60_000);
        if (recent.length >= 5) return send(ws, { type: "error", error: "rate_limited" });
        recent.push(now());
        pairStartLog.set(ip, recent);
        // forceNew (or a fresh start) invalidates this phone's previous code.
        if (clientId) {
          const oldHash = pairingByClient.get(clientId);
          if (oldHash) pairingSessions.delete(oldHash);
        }
        let code, codeHash;
        do {
          code = String(100000 + crypto.randomInt(900000));
          codeHash = crypto.createHash("sha256").update(code).digest("hex");
        } while (pairingSessions.has(codeHash));
        pairingSessions.set(codeHash, {
          ws, code, clientId, expiresAt: now() + 5 * 60_000, attempts: 0,
        });
        if (clientId) pairingByClient.set(clientId, codeHash);
        return send(ws, { type: "pair_code", code, expiresInSeconds: 300, serverTimeMs: now() });
      }

      if (msg.type === "paired_ack") {
        const pending = pendingPairings.get(msg.deviceId);
        if (!pending || pending.ws !== ws || now() > pending.expiresAt) {
          pendingPairings.delete(msg.deviceId);
          return send(ws, { type: "error", error: "pairing_not_pending" });
        }
        const expected = hmacHex(pending.secret, `paired|${msg.deviceId}|${challenge}`);
        if (!timingSafeEqualStr(msg.proof ?? "", expected)) return send(ws, { type: "error", error: "bad_proof" });
        pendingPairings.delete(msg.deviceId);
        devices.set(msg.deviceId, {
          secret: pending.secret, createdAt: now(), lastSeenAt: now(), ws,
          appVersion: sanitizeAppVersion(msg.appVersion),
          capabilities: sanitizeCapabilities(msg.capabilities),
        });
        ws.deviceId = msg.deviceId;
        persist();
        return send(ws, { type: "hello_ok", deviceId: msg.deviceId, paired: true, serverTimeMs: now() });
      }

      if (msg.type === "hello") {
        const device = devices.get(msg.deviceId);
        if (!device) return send(ws, { type: "error", error: "unknown_device" });
        const expected = hmacHex(device.secret, `hello|${msg.deviceId}|${challenge}`);
        if (!timingSafeEqualStr(msg.proof ?? "", expected)) return send(ws, { type: "error", error: "bad_proof" });
        if (device.ws && device.ws !== ws) device.ws.close(4002, "replaced");
        device.ws = ws;
        device.lastSeenAt = now();
        device.appVersion = sanitizeAppVersion(msg.appVersion);
        device.capabilities = sanitizeCapabilities(msg.capabilities);
        ws.deviceId = msg.deviceId;
        persist();
        return send(ws, { type: "hello_ok", deviceId: msg.deviceId, serverTimeMs: now() });
      }

      if (msg.type === "result") {
        const pending = pendingCommands.get(msg.id);
        if (!pending || pending.deviceId !== ws.deviceId) return;
        const device = devices.get(ws.deviceId);
        if (!device) return; // revoked while the command was in flight
        const result = typeof msg.result === "string" ? msg.result.slice(0, 20_000) : "";
        const expected = hmacHex(device.secret, `result|${msg.id}|${result}`);
        pendingCommands.delete(msg.id);
        clearTimeout(pending.timer);
        if (!timingSafeEqualStr(msg.signature ?? "", expected)) {
          return pending.reject(Object.assign(new Error("bad_result_signature"), { status: 502 }));
        }
        device.lastSeenAt = now();
        return pending.resolve(result);
      }

      return send(ws, { type: "error", error: "unknown_type" });
    }

    ws.on("close", () => {
      // Pairing sessions deliberately survive a socket close so the same
      // code can be re-delivered on reconnect; the heartbeat prunes them
      // at expiry and pairing consumes them single-use.
      if (ws.deviceId) {
        const device = devices.get(ws.deviceId);
        if (device?.ws === ws) device.ws = null;
      }
    });
  });

  const heartbeat = setInterval(() => {
    for (const ws of wss.clients) {
      if (!ws.isAlive) { try { ws.terminate(); } catch { /* gone */ } continue; }
      ws.isAlive = false;
      try { ws.ping(); } catch { try { ws.terminate(); } catch { /* gone */ } }
    }
    for (const [hash, s] of pairingSessions) {
      if (now() > s.expiresAt) {
        pairingSessions.delete(hash);
        if (s.clientId && pairingByClient.get(s.clientId) === hash) pairingByClient.delete(s.clientId);
      }
    }
    for (const [id, p] of pendingPairings) if (now() > p.expiresAt) pendingPairings.delete(id);
  }, 30_000);
  heartbeat.unref();

  return {
    server,
    wss,
    devices,
    listen(port = Number(process.env.PORT ?? 8080), host = "0.0.0.0") {
      return new Promise((resolve) => server.listen(port, host, () => resolve(server.address())));
    },
    async close() {
      clearInterval(heartbeat);
      for (const pending of pendingCommands.values()) {
        clearTimeout(pending.timer);
        pending.reject(Object.assign(new Error("relay_shutting_down"), { status: 503 }));
      }
      pendingCommands.clear();
      for (const ws of wss.clients) { try { ws.terminate(); } catch { /* gone */ } }
      await new Promise((resolve) => wss.close(resolve));
      server.closeIdleConnections?.();
      await new Promise((resolve) => server.close(resolve));
    },
  };
}

if (import.meta.url === `file://${process.argv[1]}`) {
  const relay = createRelay();
  const address = await relay.listen();
  console.log(`jojo-phone-bridge relay listening on ${address.address}:${address.port}`);

  let shuttingDown = false;
  async function shutdown(signal, code = 0) {
    if (shuttingDown) return;
    shuttingDown = true;
    console.log(`received ${signal}, shutting down gracefully`);
    const force = setTimeout(() => process.exit(code), 10_000);
    force.unref();
    try { await relay.close(); } catch { /* exit anyway */ }
    process.exit(code);
  }
  process.on("SIGTERM", () => shutdown("SIGTERM"));
  process.on("SIGINT", () => shutdown("SIGINT"));
  process.on("unhandledRejection", (err) => {
    console.error(`unhandled rejection (relay stays up): ${err?.message ?? err}`);
  });
  process.on("uncaughtException", (err) => {
    console.error(`uncaught exception: ${err.message}`);
    shutdown("uncaughtException", 1);
  });
}
