import test from "node:test";
import assert from "node:assert/strict";
import crypto from "node:crypto";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import WebSocket from "ws";
import { createRelay, hmacHex, validCommand, sanitizeCapabilities, LEGACY_CAPABILITIES } from "../server.mjs";

const ADMIN = "test-admin-token-0123456789";

async function startRelay(t, options = {}) {
  const relay = createRelay({ adminToken: ADMIN, commandTimeoutMs: 3000, ...options });
  const address = await relay.listen(0, "127.0.0.1");
  t.after(() => relay.close());
  return { relay, base: `http://127.0.0.1:${address.port}`, wsUrl: `ws://127.0.0.1:${address.port}/ws/device` };
}

function connectPhone(wsUrl) {
  return new Promise((resolve, reject) => {
    const ws = new WebSocket(wsUrl);
    const waiters = [];
    const queue = [];
    ws.on("message", (raw) => {
      const msg = JSON.parse(raw.toString());
      const waiter = waiters.findIndex((w) => w.type === msg.type);
      if (waiter >= 0) waiters.splice(waiter, 1)[0].resolve(msg);
      else queue.push(msg);
    });
    ws.on("error", reject);
    ws.next = (type) => new Promise((res, rej) => {
      const i = queue.findIndex((m) => m.type === type);
      if (i >= 0) return res(queue.splice(i, 1)[0]);
      const timer = setTimeout(() => rej(new Error(`timeout waiting for ${type}`)), 3000);
      waiters.push({ type, resolve: (m) => { clearTimeout(timer); res(m); } });
    });
    ws.on("open", async () => {
      const challenge = await ws.next("challenge");
      ws.challenge = challenge.nonce;
      ws.challengeMsg = challenge;
      resolve(ws);
    });
  });
}

async function api(base, method, pathname, body, token = ADMIN) {
  const res = await fetch(base + pathname, {
    method,
    headers: { authorization: `Bearer ${token}`, "content-type": "application/json" },
    body: body === undefined ? undefined : JSON.stringify(body),
  });
  return { status: res.status, body: await res.json() };
}

/** Full pairing; returns { ws, deviceId, secret }. Pass { legacy: true } to
 * simulate a pre-capability-negotiation APK (no appVersion/capabilities). */
async function pairPhone(t, base, wsUrl, opts = {}) {
  const ws = await connectPhone(wsUrl);
  t.after(() => ws.terminate());
  ws.send(JSON.stringify({ type: "pair_start" }));
  const { code } = await ws.next("pair_code");
  assert.match(code, /^\d{6}$/);
  const paired = await api(base, "POST", "/api/pair", { code });
  assert.equal(paired.status, 200);
  const msg = await ws.next("paired");
  assert.equal(msg.deviceId, paired.body.deviceId);
  const secret = Buffer.from(msg.secret, "base64");
  assert.equal(secret.length, 32);
  ws.send(JSON.stringify({
    type: "paired_ack", deviceId: msg.deviceId,
    ...(opts.legacy ? {} : {
      appVersion: "0.2.2",
      capabilities: ["snapshot", "back", "scroll", "tap", "tapText", "type", "openChrome", "openUrl"],
    }),
    proof: hmacHex(secret, `paired|${msg.deviceId}|${ws.challenge}`),
  }));
  const ok = await ws.next("hello_ok");
  assert.equal(ok.deviceId, msg.deviceId);
  return { ws, deviceId: msg.deviceId, secret };
}

test("command validation mirrors the Android parser", () => {
  assert.ok(validCommand("snapshot"));
  assert.ok(validCommand("tap:10:20"));
  assert.ok(validCommand("type:سلام"));
  assert.ok(!validCommand("shell:rm -rf"));
  assert.ok(!validCommand("tap:99999:1"));
  assert.ok(!validCommand("tapText:  "));
  assert.ok(!validCommand(""));
  assert.ok(validCommand("openChrome"));
  assert.ok(validCommand("openUrl:https://example.com/path?q=1"));
  assert.ok(!validCommand("openUrl:http://example.com/"));
  assert.ok(!validCommand("openUrl:https://user:pass@example.com/"));
  assert.ok(!validCommand("openUrl:javascript:alert(1)"));
  assert.ok(!validCommand("openUrl:https://localhost/"));
});

test("admin API requires the token; health is public", async (t) => {
  const { base } = await startRelay(t);
  const health = await fetch(`${base}/health`);
  assert.equal(health.status, 200);
  assert.equal((await api(base, "GET", "/api/status", undefined, "wrong-token-0123456789")).status, 401);
  assert.equal((await api(base, "GET", "/api/status")).status, 200);
});

test("pairing is single-use and needs the admin token", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const ws = await connectPhone(wsUrl);
  t.after(() => ws.terminate());
  ws.send(JSON.stringify({ type: "pair_start" }));
  const { code } = await ws.next("pair_code");
  assert.equal((await api(base, "POST", "/api/pair", { code }, "wrong-token-0123456789")).status, 401);
  assert.equal((await api(base, "POST", "/api/pair", { code: "000000" })).status, 404);
  assert.equal((await api(base, "POST", "/api/pair", { code })).status, 200);
  assert.equal((await api(base, "POST", "/api/pair", { code })).status, 404); // single use
});

test("HMAC command round-trip with signed result", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const { ws, deviceId, secret } = await pairPhone(t, base, wsUrl);

  const commandPromise = api(base, "POST", "/api/command", { command: "snapshot" });
  const cmd = await ws.next("command");
  // Phone-side verification, same rules as Android CommandAuthenticator.
  const [nonce, expiry, command] = cmd.envelope.split("|");
  assert.equal(command, "snapshot");
  assert.ok(nonce.length >= 8);
  // 120s envelope window, judged by the phone on relay-corrected time.
  assert.ok(Number(expiry) > Date.now() + 110_000 && Number(expiry) < Date.now() + 125_000);
  assert.equal(cmd.signature, hmacHex(secret, cmd.envelope));
  assert.ok(Math.abs(cmd.serverTimeMs - Date.now()) < 5_000);
  assert.ok(Math.abs(ws.challengeMsg.serverTimeMs - Date.now()) < 5_000);

  const result = "snapshot:\nExample Domain";
  ws.send(JSON.stringify({
    type: "result", id: cmd.id, result,
    signature: hmacHex(secret, `result|${cmd.id}|${result}`),
  }));
  const out = await commandPromise;
  assert.equal(out.status, 200);
  assert.equal(out.body.deviceId, deviceId);
  assert.equal(out.body.result, result);
});

test("forged result signature is rejected", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const { ws } = await pairPhone(t, base, wsUrl);
  const commandPromise = api(base, "POST", "/api/command", { command: "back" });
  const cmd = await ws.next("command");
  ws.send(JSON.stringify({ type: "result", id: cmd.id, result: "ok:back", signature: "00".repeat(32) }));
  const out = await commandPromise;
  assert.equal(out.status, 502);
  assert.equal(out.body.error, "bad_result_signature");
});

test("reconnect hello requires proof of the device secret", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const { deviceId, secret } = await pairPhone(t, base, wsUrl);

  const bad = await connectPhone(wsUrl);
  t.after(() => bad.terminate());
  bad.send(JSON.stringify({ type: "hello", deviceId, proof: "00".repeat(32) }));
  assert.equal((await bad.next("error")).error, "bad_proof");

  const good = await connectPhone(wsUrl);
  t.after(() => good.terminate());
  good.send(JSON.stringify({
    type: "hello", deviceId,
    proof: hmacHex(secret, `hello|${deviceId}|${good.challenge}`),
  }));
  assert.equal((await good.next("hello_ok")).deviceId, deviceId);
});

test("command to offline device and invalid command fail cleanly", async (t) => {
  const { base } = await startRelay(t);
  assert.equal((await api(base, "POST", "/api/command", { command: "snapshot" })).status, 409);
  assert.equal((await api(base, "POST", "/api/command", { command: "shell:rm" })).status, 400);
});

test("revoke deletes the device and its secret", async (t) => {
  const { base, wsUrl, relay } = await startRelay(t);
  const { deviceId } = await pairPhone(t, base, wsUrl);
  assert.equal((await api(base, "DELETE", `/api/devices/${deviceId}`)).status, 200);
  assert.equal(relay.devices.has(deviceId), false);
  assert.equal((await api(base, "POST", "/api/command", { command: "snapshot", deviceId })).status, 409);
});

test("secrets persist AES-GCM encrypted and reload", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jojo-relay-"));
  const dbPath = path.join(dir, "devices.json");
  const masterKey = crypto.randomBytes(32).toString("hex");
  const first = await startRelay(t, { dbPath, masterKey });
  const { deviceId, secret } = await pairPhone(t, first.base, first.wsUrl);
  const onDisk = fs.readFileSync(dbPath, "utf8");
  assert.ok(!onDisk.includes(secret.toString("base64")), "secret must not be plaintext on disk");
  await first.relay.close();

  const second = createRelay({ adminToken: ADMIN, dbPath, masterKey });
  t.after(() => second.close());
  assert.ok(second.devices.get(deviceId)?.secret.equals(secret));
  assert.throws(() => createRelay({ adminToken: ADMIN, dbPath }), /RELAY_MASTER_KEY/);
});

const COMMAND = "test-command-token-0123456789abcdef";

test("command token: status+command only, never pair/revoke", async (t) => {
  const { base, wsUrl } = await startRelay(t, { commandToken: COMMAND });
  const { ws, deviceId, secret } = await pairPhone(t, base, wsUrl);
  assert.equal((await api(base, "GET", "/api/status", undefined, COMMAND)).status, 200);
  assert.equal((await api(base, "POST", "/api/pair", { code: "123456" }, COMMAND)).status, 403);
  assert.equal((await api(base, "DELETE", `/api/devices/${deviceId}`, undefined, COMMAND)).status, 403);
  const p = api(base, "POST", "/api/command", { command: "snapshot" }, COMMAND);
  const cmd = await ws.next("command");
  ws.send(JSON.stringify({ type: "result", id: cmd.id, result: "ok",
    signature: hmacHex(secret, `result|${cmd.id}|ok`) }));
  assert.equal((await p).status, 200);
});

test("command token: verb allowlist and rate limit", async (t) => {
  const { base } = await startRelay(t, { commandToken: COMMAND, commandAllow: "snapshot", commandRateLimit: 2 });
  assert.equal((await api(base, "POST", "/api/command", { command: "type:hi" }, COMMAND)).status, 403);
  assert.equal((await api(base, "POST", "/api/command", { command: "snapshot" }, COMMAND)).status, 409);
  assert.equal((await api(base, "POST", "/api/command", { command: "snapshot" }, COMMAND)).status, 409);
  assert.equal((await api(base, "POST", "/api/command", { command: "snapshot" }, COMMAND)).status, 429);
  // Admin is not rate limited and not verb restricted.
  assert.equal((await api(base, "POST", "/api/command", { command: "type:hi" })).status, 409);
});

test("command token must be long and differ from admin", async (t) => {
  assert.throws(() => createRelay({ adminToken: ADMIN, commandToken: "short" }), /COMMAND_TOKEN/);
  assert.throws(() => createRelay({ adminToken: ADMIN, commandToken: ADMIN }), /differ/);
});

test("legacy APK: openChrome refused as unsupported, snapshot still works", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const { ws, secret } = await pairPhone(t, base, wsUrl, { legacy: true });

  // This is the exact failure seen live: a pre-0.2.1 APK answered
  // bad_signature_or_expired for openChrome. Now the relay refuses up front.
  const refused = await api(base, "POST", "/api/command", { command: "openChrome" });
  assert.equal(refused.status, 409);
  assert.equal(refused.body.error, "unsupported_command_update_app");
  assert.equal(refused.body.command, "openChrome");
  assert.deepEqual(refused.body.capabilities, LEGACY_CAPABILITIES);

  const status = await api(base, "GET", "/api/status");
  assert.equal(status.body.devices[0].appVersion, null);
  assert.deepEqual(status.body.devices[0].capabilities, LEGACY_CAPABILITIES);

  const p = api(base, "POST", "/api/command", { command: "snapshot" });
  const cmd = await ws.next("command");
  ws.send(JSON.stringify({ type: "result", id: cmd.id, result: "ok",
    signature: hmacHex(secret, `result|${cmd.id}|ok`) }));
  assert.equal((await p).status, 200);
});

test("capability negotiation: new APK accepts openChrome, status shows version", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const { ws, secret } = await pairPhone(t, base, wsUrl);
  const status = await api(base, "GET", "/api/status");
  assert.equal(status.body.devices[0].appVersion, "0.2.2");
  assert.ok(status.body.devices[0].capabilities.includes("openChrome"));

  const p = api(base, "POST", "/api/command", { command: "openChrome" });
  const cmd = await ws.next("command");
  assert.ok(cmd.envelope.endsWith("|openChrome"));
  assert.equal(cmd.signature, hmacHex(secret, cmd.envelope));
  ws.send(JSON.stringify({ type: "result", id: cmd.id, result: "ok:openChrome",
    signature: hmacHex(secret, `result|${cmd.id}|ok:openChrome`) }));
  const out = await p;
  assert.equal(out.status, 200);
  assert.equal(out.body.result, "ok:openChrome");
});

test("sanitizeCapabilities drops unknown verbs, falls back to legacy", () => {
  assert.deepEqual(sanitizeCapabilities(undefined), LEGACY_CAPABILITIES);
  assert.deepEqual(sanitizeCapabilities(["shell", "rm"]), LEGACY_CAPABILITIES);
  assert.deepEqual(sanitizeCapabilities(["snapshot", "snapshot", "openChrome"]), ["snapshot", "openChrome"]);
});

test("status/command after restart with persisted offline device do not crash", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jojo-relay-"));
  const dbPath = path.join(dir, "devices.json");
  const masterKey = crypto.randomBytes(32).toString("hex");
  const first = await startRelay(t, { dbPath, masterKey });
  const { deviceId } = await pairPhone(t, first.base, first.wsUrl);
  await first.relay.close();

  // Reloaded device has ws=null until the phone reconnects.
  const second = await startRelay(t, { dbPath, masterKey });
  const status = await api(second.base, "GET", "/api/status");
  assert.equal(status.status, 200);
  assert.equal(status.body.devices[0].id, deviceId);
  assert.equal(status.body.devices[0].online, false);
  assert.equal((await api(second.base, "POST", "/api/command", { command: "snapshot" })).status, 409);
  assert.equal((await api(second.base, "POST", "/api/command", { command: "openChrome", deviceId })).status, 409);
});

test("pairing code is stable across reconnect, forceNew replaces it", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const clientId = "phone-client-1234";
  const first = await connectPhone(wsUrl);
  first.send(JSON.stringify({ type: "pair_start", clientId }));
  const code1 = await first.next("pair_code");
  assert.match(code1.code, /^\d{6}$/);
  assert.ok(code1.expiresInSeconds > 290 && code1.expiresInSeconds <= 300);
  first.terminate(); // socket drop must NOT invalidate the code

  const second = await connectPhone(wsUrl);
  t.after(() => second.terminate());
  second.send(JSON.stringify({ type: "pair_start", clientId }));
  const code2 = await second.next("pair_code");
  assert.equal(code2.code, code1.code); // same code, not a new one
  assert.ok(code2.expiresInSeconds <= code1.expiresInSeconds);

  // The stable code still pairs, and pairing lands on the new socket.
  const paired = await api(base, "POST", "/api/pair", { code: code1.code });
  assert.equal(paired.status, 200);
  const msg = await second.next("paired");
  assert.equal(msg.deviceId, paired.body.deviceId);

  // forceNew mints a different code and kills the previous one.
  const third = await connectPhone(wsUrl);
  t.after(() => third.terminate());
  third.send(JSON.stringify({ type: "pair_start", clientId }));
  const code3 = await third.next("pair_code");
  third.send(JSON.stringify({ type: "pair_start", clientId, forceNew: true }));
  const code4 = await third.next("pair_code");
  assert.notEqual(code4.code, code3.code);
  assert.equal((await api(base, "POST", "/api/pair", { code: code3.code })).status, 404);
});

test("stale cleanup removes only offline devices past the threshold (admin only)", async (t) => {
  const { base, wsUrl, relay } = await startRelay(t, { commandToken: COMMAND });
  const stale = await pairPhone(t, base, wsUrl);
  const fresh = await pairPhone(t, base, wsUrl);
  // Simulate: stale device offline and unseen for 40 days; fresh stays online.
  const staleDevice = relay.devices.get(stale.deviceId);
  staleDevice.ws = null;
  staleDevice.lastSeenAt = Date.now() - 40 * 24 * 3600_000;

  // COMMAND_TOKEN must not be able to clean up (delete) devices.
  assert.equal((await api(base, "POST", "/api/devices/cleanup", { olderThanMs: 0 }, COMMAND)).status, 403);
  // Default threshold is 30 days: the 40-day offline device goes, online stays.
  const out = await api(base, "POST", "/api/devices/cleanup", {});
  assert.equal(out.status, 200);
  assert.deepEqual(out.body.removed, [stale.deviceId]);
  assert.equal(out.body.remaining, 1);
  assert.ok(relay.devices.has(fresh.deviceId));
  // Even olderThanMs=0 never removes an online device.
  const out2 = await api(base, "POST", "/api/devices/cleanup", { olderThanMs: 0 });
  assert.deepEqual(out2.body.removed, []);
  assert.equal((await api(base, "POST", "/api/devices/cleanup", { olderThanMs: -1 })).status, 400);
});

test("corrupt device DB is quarantined, relay starts instead of crash-looping", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jojo-relay-"));
  const dbPath = path.join(dir, "devices.json");
  fs.writeFileSync(dbPath, "not json at all {{{");
  const masterKey = crypto.randomBytes(32).toString("hex");
  const { base, relay } = await startRelay(t, { dbPath, masterKey });
  assert.equal(relay.devices.size, 0);
  assert.equal((await fetch(`${base}/health`)).status, 200);
  assert.ok(fs.readdirSync(dir).some((f) => f.includes(".corrupt-")), "bad DB quarantined");
  // Wrong master key on a valid DB: same graceful path, no crash loop.
  const db2 = path.join(dir, "devices2.json");
  const good = await startRelay(t, { dbPath: db2, masterKey });
  await pairPhone(t, good.base, good.wsUrl);
  await good.relay.close();
  const wrong = createRelay({ adminToken: ADMIN, dbPath: db2, masterKey: crypto.randomBytes(32).toString("hex") });
  t.after(() => wrong.close());
  assert.equal(wrong.devices.size, 0);
});

test("persist failure does not crash pairing (disk error is logged, memory kept)", async (t) => {
  const dir = fs.mkdtempSync(path.join(os.tmpdir(), "jojo-relay-"));
  const blocker = path.join(dir, "blocker");
  fs.writeFileSync(blocker, "a file, not a directory");
  const dbPath = path.join(blocker, "devices.json"); // mkdir under a file fails
  const masterKey = crypto.randomBytes(32).toString("hex");
  const { base, wsUrl } = await startRelay(t, { dbPath, masterKey });
  const { deviceId } = await pairPhone(t, base, wsUrl); // persist throws inside, must be swallowed
  const status = await api(base, "GET", "/api/status");
  assert.equal(status.status, 200);
  assert.equal(status.body.devices[0].id, deviceId);
  assert.equal(status.body.devices[0].online, true);
});

test("malformed ws messages and abrupt disconnects do not crash the relay", async (t) => {
  const { base, wsUrl } = await startRelay(t);
  const ws = await connectPhone(wsUrl);
  ws.send("not json");
  ws.send(JSON.stringify({ type: 42 }));
  ws.send(JSON.stringify({ type: "result", id: "x", result: "y", signature: "z" }));
  ws.send(JSON.stringify({ type: "hello", deviceId: { evil: true }, proof: null }));
  ws.send(JSON.stringify({ type: "paired_ack", deviceId: ["x"], proof: 123 }));
  ws.terminate(); // abrupt drop, no close frame
  const ws2 = await connectPhone(wsUrl);
  t.after(() => ws2.terminate());
  ws2.send(JSON.stringify({ type: "pair_start", clientId: "phone-client-9999" }));
  assert.match((await ws2.next("pair_code")).code, /^\d{6}$/);
  assert.equal((await fetch(`${base}/health`)).status, 200);
});

test("oversized and malformed HTTP bodies get clean errors, socket stays usable", async (t) => {
  const { base } = await startRelay(t);
  const big = await fetch(`${base}/api/command`, {
    method: "POST",
    headers: { authorization: `Bearer ${ADMIN}`, "content-type": "application/json" },
    body: JSON.stringify({ command: "type:" + "x".repeat(40_000) }),
  });
  assert.equal(big.status, 413);
  const bad = await fetch(`${base}/api/command`, {
    method: "POST",
    headers: { authorization: `Bearer ${ADMIN}`, "content-type": "application/json" },
    body: "{broken json",
  });
  assert.equal(bad.status, 400);
  assert.equal((await api(base, "GET", "/api/status")).status, 200);
});

test("SIGTERM shuts down gracefully with exit code 0 (Railway redeploy)", async (t) => {
  const { spawn } = await import("node:child_process");
  const port = 18000 + Math.floor(Math.random() * 2000);
  const child = spawn(process.execPath, [new URL("../server.mjs", import.meta.url).pathname], {
    env: { ...process.env, ADMIN_TOKEN: ADMIN, PORT: String(port), DB_PATH: "", COMMAND_TOKEN: "" },
    stdio: ["ignore", "pipe", "pipe"],
  });
  t.after(() => child.kill("SIGKILL"));
  let out = "";
  child.stdout.on("data", (d) => { out += d; });
  const deadline = Date.now() + 10_000;
  while (!out.includes("listening")) {
    if (Date.now() > deadline) throw new Error(`relay did not start: ${out}`);
    await new Promise((r) => setTimeout(r, 50));
  }
  const exited = new Promise((resolve) => child.on("exit", (code, signal) => resolve({ code, signal })));
  child.kill("SIGTERM");
  const { code, signal } = await exited;
  assert.equal(signal, null);
  assert.equal(code, 0);
  assert.match(out, /shutting down gracefully/);
});
