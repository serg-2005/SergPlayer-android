#!/usr/bin/env node
import fs from 'node:fs';
import path from 'node:path';
import { fileURLToPath } from 'node:url';

const __dirname = path.dirname(fileURLToPath(import.meta.url));
const ROOT = path.resolve(__dirname, '..');
const GRADLE_FILE = path.join(ROOT, 'android', 'app', 'build.gradle.kts');
const CARGO_FILE = path.join(ROOT, 'rust-core', 'Cargo.toml');

function readCurrentVersion() {
  const raw = fs.readFileSync(GRADLE_FILE, 'utf8');
  const m = raw.match(/versionName\s*=\s*"(\d+\.\d+\.\d+)/);
  if (!m) throw new Error('Unable to parse versionName from build.gradle.kts');
  return m[1];
}

function setVersion(ver) {
  if (!/^\d+\.\d+\.\d+$/.test(ver)) {
    throw new Error(`Invalid version format: ${ver}`);
  }
  const parts = ver.split('.').map(Number);
  const code = parts[0] * 10000 + parts[1] * 100 + parts[2];

  let gradle = fs.readFileSync(GRADLE_FILE, 'utf8');
  gradle = gradle.replace(/(versionCode\s*=\s*)\d+/, `$1${code}`);
  gradle = gradle.replace(/(versionName\s*=\s*")[^"]+(")/, `$1${ver}-lite$2`);
  fs.writeFileSync(GRADLE_FILE, gradle, 'utf8');

  let cargo = fs.readFileSync(CARGO_FILE, 'utf8');
  cargo = cargo.replace(/^(version\s*=\s*")[^"]+(")/m, `$1${ver}$2`);
  fs.writeFileSync(CARGO_FILE, cargo, 'utf8');
}

const cmd = process.argv[2] || 'get';
if (cmd === 'get') {
  console.log(readCurrentVersion());
} else if (cmd === 'next') {
  const p = readCurrentVersion().split('.').map(Number);
  console.log(`${p[0]}.${p[1]}.${p[2] + 1}`);
} else if (cmd === 'set') {
  setVersion(process.argv[3] || '');
} else if (cmd === 'now') {
  const d = new Date();
  const pad = (n) => String(n).padStart(2, '0');
  console.log(`${d.getFullYear()}-${pad(d.getMonth() + 1)}-${pad(d.getDate())} ${pad(d.getHours())}:${pad(d.getMinutes())}`);
} else {
  console.error(`Unknown command: ${cmd}`);
  process.exit(1);
}
