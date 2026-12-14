#!/usr/bin/env node
import { execFileSync } from "node:child_process";
import { existsSync } from "node:fs";
import { join } from "node:path";

const adb = process.env.ADB || "/home/polzovatel/platform-tools/adb";
const pkg = "com.automate";
const apk = join(process.cwd(), "app/build/outputs/apk/release/app-release.apk");

function run(args, opts = {}) {
  return execFileSync(adb, args, {
    encoding: "utf8",
    stdio: ["ignore", "pipe", "pipe"],
    ...opts,
  });
}

function fail(message) {
  console.error("INSTALL+LAUNCH FAILED: " + message);
  process.exit(1);
}

function pickSerial() {
  if (process.env.ADB_SERIAL) return process.env.ADB_SERIAL;
  const out = run(["devices"]);
  for (const line of out.split("\n")) {
    const m = line.trim().match(/^(\S+)\s+device$/);
    if (m) return m[1];
  }
  return null;
}

function sleep(ms) {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

const serial = pickSerial();
if (!serial) fail("no connected adb device");
const s = ["-s", serial];

if (!existsSync(apk)) fail("missing " + apk);
console.log("Device: " + serial);

let installOut = "";
try {
  installOut = run([...s, "install", "-r", apk]);
} catch (e) {
  installOut = (e.stdout || "") + (e.stderr || "");
}
if (!/Success/.test(installOut)) {
  fail("adb install failed:\n" + installOut.trim());
}
console.log("Install: Success");

try {
  run([...s, "shell", "am", "force-stop", pkg]);
} catch {}
try {
  run([...s, "logcat", "-c"]);
} catch {}
run([...s, "shell", "am", "start", "-W", "-n", pkg + "/.MainActivity"]);
await sleep(6000);

function pid() {
  try {
    return run([...s, "shell", "pidof", pkg]).trim();
  } catch {
    return "";
  }
}

function crashLog() {
  let log = "";
  try {
    log = run([...s, "logcat", "-d", "-v", "brief"]);
  } catch {}
  if (/FATAL EXCEPTION/.test(log) && new RegExp("Process: " + pkg.replace(/\./g, "\\.")).test(log)) {
    return log;
  }
  return null;
}

if (!pid()) fail("app process is not running after launch");
const crash1 = crashLog();
if (crash1) fail("fatal exception on startup:\n" + crash1.split("\n").filter((l) => /FATAL|Exception|Process:/.test(l)).join("\n"));

run([...s, "shell", "am", "start", "-n", pkg + "/.MainActivity", "-a", "OPEN_REGULARIZATION"]);
await sleep(5000);

if (!pid()) fail("app process died after opening the regularization screen");
const crash2 = crashLog();
if (crash2) fail("fatal exception on regularization screen:\n" + crash2.split("\n").filter((l) => /FATAL|Exception|Process:/.test(l)).join("\n"));

console.log("INSTALL+LAUNCH OK");
