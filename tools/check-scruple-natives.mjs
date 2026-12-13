#!/usr/bin/env node
// G3: verify the debug APK packages the Scruple FFI + JNA dispatch natives
// for arm64-v8a (the only ABI the app ships, matching the SDK's prebuilt lib).
import { readdirSync, statSync } from "node:fs";
import { spawnSync } from "node:child_process";
import { dirname, join, resolve } from "node:path";
import { fileURLToPath } from "node:url";

const root = resolve(dirname(fileURLToPath(import.meta.url)), "..");
const apkDir = join(root, "app/build/outputs/apk/debug");

let apks = [];
try {
  apks = readdirSync(apkDir).filter((f) => f.endsWith(".apk"));
} catch {
  /* handled below */
}
if (apks.length === 0) {
  console.error("natives FAIL: no debug APK found — run assembleDebug first");
  process.exit(1);
}
const apk = apks
  .map((f) => join(apkDir, f))
  .sort((a, b) => statSync(b).mtimeMs - statSync(a).mtimeMs)[0];

// `unzip -l` lists entries; fall back to `jar tf` if unzip is missing.
let listing = spawnSync("unzip", ["-l", apk], { encoding: "utf8" });
if (listing.status !== 0) {
  listing = spawnSync("jar", ["tf", apk], { encoding: "utf8" });
}
if (listing.status !== 0) {
  console.error("natives FAIL: cannot list APK contents (need unzip or jar)");
  process.exit(1);
}

const entries = listing.stdout;
const required = [
  "lib/arm64-v8a/libscruple_cash_ffi.so",
  "lib/arm64-v8a/libjnidispatch.so",
];
const missing = required.filter((e) => !entries.includes(e));
if (missing.length > 0) {
  console.error(`natives FAIL: missing in ${apk}:`);
  for (const m of missing) console.error("  " + m);
  process.exit(1);
}
console.log(`natives ok (${apk})`);
