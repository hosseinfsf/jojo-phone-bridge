#!/usr/bin/env node
// Muse-side helper: send one command through the relay and print the result.
//
//   RELAY_URL=https://your-relay.up.railway.app \
//   COMMAND_TOKEN=... \
//   node tools/send-command.mjs snapshot
//   node tools/send-command.mjs "tapText:Login"
//   node tools/send-command.mjs --pair 123456
//   node tools/send-command.mjs --status
//
// The token stays in the environment; never pass it as an argument or in chat.

const base = (process.env.RELAY_URL ?? "").replace(/\/$/, "");
// Prefer the least-privilege COMMAND_TOKEN; --pair still needs ADMIN_TOKEN.
const token = process.argv[2] === "--pair"
  ? (process.env.ADMIN_TOKEN ?? "")
  : (process.env.COMMAND_TOKEN || process.env.ADMIN_TOKEN || "");
if (!base.startsWith("https://") || token.length < 16) {
  console.error("Set RELAY_URL=https://... and COMMAND_TOKEN (or ADMIN_TOKEN for --pair) in the environment.");
  process.exit(2);
}

const args = process.argv.slice(2);
let method = "POST";
let pathname = "/api/command";
let body;
if (args[0] === "--status") {
  method = "GET";
  pathname = "/api/status";
} else if (args[0] === "--pair" && /^\d{6}$/.test(args[1] ?? "")) {
  pathname = "/api/pair";
  body = { code: args[1] };
} else if (args.length === 1) {
  body = { command: args[0], deviceId: process.env.DEVICE_ID || undefined };
} else {
  console.error('Usage: send-command.mjs <command> | --pair <6-digit-code> | --status');
  process.exit(2);
}

const res = await fetch(base + pathname, {
  method,
  headers: { authorization: `Bearer ${token}`, "content-type": "application/json" },
  body: body === undefined ? undefined : JSON.stringify(body),
});
const out = await res.json().catch(() => ({}));
if (!res.ok) {
  console.error(`relay error ${res.status}: ${out.error ?? "unknown"}`);
  process.exit(1);
}
console.log(out.result ?? JSON.stringify(out, null, 2));
