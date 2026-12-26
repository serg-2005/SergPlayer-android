#!/usr/bin/env node
/**
 * Syncs clean source to `serg-2005/SergPlayer-android` (without builtin plugins),
 * builds the `--full` Android Release APKs locally, and publishes all 5 ABI APKs
 * (`armeabi-v7a`, `arm64-v8a`, `x86`, `x86_64`, `universal`) + `release-checksums.json`
 * to GitHub Releases.
 *
 * Usage:
 *   node tools/publish-release.mjs [--bump] [--skip-build] [--skip-sync] [--notes "..."]
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import { spawnSync } from 'node:child_process';
import { fileURLToPath } from 'node:url';

const __filename = fileURLToPath(import.meta.url);
const __dirname = path.dirname(__filename);
const ROOT = path.resolve(__dirname, '..');
const REPO = process.env.GITHUB_REPOSITORY || 'serg-2005/SergPlayer-android';

const GRADLE_FILE = path.join(ROOT, 'android', 'app', 'build.gradle.kts');
const CARGO_FILE = path.join(ROOT, 'rust-core', 'Cargo.toml');

function parseArgs(argv) {
  const opts = {
    bump: false,
    skipBuild: false,
    skipSync: false,
    notes: '',
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--bump') opts.bump = true;
    else if (a === '--skip-build') opts.skipBuild = true;
    else if (a === '--skip-sync') opts.skipSync = true;
    else if (a === '--notes' && argv[i + 1]) opts.notes = argv[++i];
  }
  return opts;
}

function runChecked(cmd, args, cwd = ROOT) {
  const res = spawnSync(cmd, args, { cwd, shell: true, stdio: 'inherit' });
  if (res.error) throw res.error;
  if ((res.status ?? 1) !== 0) {
    throw new Error(`Command failed (${res.status}): ${cmd} ${args.join(' ')}`);
  }
}

function readCurrentVersion() {
  const raw = fs.readFileSync(GRADLE_FILE, 'utf8');
  const m = raw.match(/versionName\s*=\s*"(\d+\.\d+\.\d+)/);
  if (!m) {
    throw new Error(`Unable to parse versionName from ${GRADLE_FILE}`);
  }
  return m[1];
}

function bumpPatchVersion() {
  const cur = readCurrentVersion();
  const parts = cur.split('.').map(Number);
  if (parts.length !== 3 || parts.some(Number.isNaN)) {
    throw new Error(`Unexpected version format: ${cur}`);
  }
  const nextVer = `${parts[0]}.${parts[1]}.${parts[2] + 1}`;
  const nextCode = parts[0] * 10000 + parts[1] * 100 + (parts[2] + 1);

  let gradleRaw = fs.readFileSync(GRADLE_FILE, 'utf8');
  gradleRaw = gradleRaw.replace(/(versionCode\s*=\s*)\d+/, `$1${nextCode}`);
  gradleRaw = gradleRaw.replace(/(versionName\s*=\s*")[^"]+(")/, `$1${nextVer}-lite$2`);
  fs.writeFileSync(GRADLE_FILE, gradleRaw, 'utf8');

  let cargoRaw = fs.readFileSync(CARGO_FILE, 'utf8');
  cargoRaw = cargoRaw.replace(/^(version\s*=\s*")[^"]+(")/m, `$1${nextVer}$2`);
  fs.writeFileSync(CARGO_FILE, cargoRaw, 'utf8');

  console.log(`[release] Bumped version: ${cur} -> ${nextVer} (versionCode=${nextCode})`);
  return nextVer;
}

function getGitHubToken() {
  const envTok = (process.env.GITHUB_TOKEN || process.env.GH_TOKEN || '').trim();
  if (envTok) return envTok;

  const res = spawnSync('git', ['credential', 'fill'], {
    cwd: ROOT,
    input: 'protocol=https\nhost=github.com\nusername=serg-2005\n\n',
    encoding: 'utf8',
  });
  if (res.status === 0 && res.stdout) {
    for (const line of res.stdout.split(/\r?\n/)) {
      if (line.startsWith('password=')) {
        const pw = line.slice('password='.length).trim();
        if (pw) return pw;
      }
    }
  }
  throw new Error('GitHub token not found in GITHUB_TOKEN/GH_TOKEN or git credential manager.');
}

async function ghApi(method, url, token, body, contentType = 'application/json') {
  const headers = {
    Accept: 'application/vnd.github+json',
    Authorization: `Bearer ${token}`,
    'User-Agent': 'sergPlayer-android-publish-release',
    'X-GitHub-Api-Version': '2022-11-28',
  };
  let payload;
  if (body !== undefined) {
    headers['Content-Type'] = contentType;
    payload = contentType === 'application/json' ? JSON.stringify(body) : body;
  }
  const res = await fetch(url, { method, headers, body: payload });
  if (res.status === 204) return null;
  const text = await res.text();
  let json = null;
  try {
    json = text ? JSON.parse(text) : null;
  } catch {
    json = null;
  }
  if (!res.ok) {
    throw new Error(`GitHub API ${method} ${url} -> HTTP ${res.status}: ${text.slice(0, 300)}`);
  }
  return json;
}

async function uploadReleaseAsset(uploadUrlTemplate, token, filename, buf, contentType) {
  const baseUploadUrl = uploadUrlTemplate.replace(/\{.*$/, '');
  const url = `${baseUploadUrl}?name=${encodeURIComponent(filename)}`;
  return ghApi('POST', url, token, buf, contentType);
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  const version = opts.bump ? bumpPatchVersion() : readCurrentVersion();
  const tag = `v${version}`;

  if (!opts.skipSync) {
    const syncBat = path.join(ROOT, '!Github_SergPlayer-sync-clean.bat');
    if (fs.existsSync(syncBat)) {
      console.log(`[release] Syncing clean source to GitHub main (${path.basename(syncBat)})...`);
      runChecked('cmd.exe', ['/c', `"${syncBat}"`, '--no-pause', `Release ${tag}`]);
    }
  }

  if (!opts.skipBuild) {
    console.log('[release] Building --full Android APKs...');
    runChecked('cmd.exe', ['/c', `"${path.join(ROOT, 'build-all.bat')}"`, '--full']);
  }

  const distDir = path.join(ROOT, 'dist');
  const apkMap = [
    { abi: 'armeabi-v7a', src: 'app-armeabi-v7a-release.apk' },
    { abi: 'arm64-v8a', src: 'app-arm64-v8a-release.apk' },
    { abi: 'x86', src: 'app-x86-release.apk' },
    { abi: 'x86_64', src: 'app-x86_64-release.apk' },
    { abi: 'universal', src: 'app-universal-release.apk' },
  ];

  const assetsToUpload = [];
  const checksums = { version, tag, repo: REPO, builtAt: new Date().toISOString(), files: {} };

  for (const item of apkMap) {
    const fullPath = path.join(distDir, item.src);
    if (!fs.existsSync(fullPath)) {
      throw new Error(`Expected APK not found: ${fullPath}`);
    }
    const buf = fs.readFileSync(fullPath);
    const sha256 = crypto.createHash('sha256').update(buf).digest('hex');
    const releaseName = `sergPlayer-lite-${version}-${item.abi}.apk`;
    assetsToUpload.push({
      name: releaseName,
      buf,
      contentType: 'application/vnd.android.package-archive',
      sha256,
    });
    checksums.files[releaseName] = { abi: item.abi, size: buf.length, sha256 };
  }

  const checksumsName = 'release-checksums.json';
  assetsToUpload.push({
    name: checksumsName,
    buf: Buffer.from(`${JSON.stringify(checksums, null, 2)}\n`, 'utf8'),
    contentType: 'application/json',
    sha256: '',
  });

  const token = getGitHubToken();
  const apiBase = `https://api.github.com/repos/${REPO}`;

  let release = null;
  try {
    release = await ghApi('GET', `${apiBase}/releases/tags/${encodeURIComponent(tag)}`, token);
    console.log(`[release] Found existing GitHub Release ${tag} (id=${release.id}), updating assets...`);
  } catch {
    console.log(`[release] Creating GitHub Release ${tag}...`);
    release = await ghApi('POST', `${apiBase}/releases`, token, {
      tag_name: tag,
      target_commitish: 'main',
      name: `sergPlayer Lite ${tag}`,
      body: opts.notes || `sergPlayer Lite ${tag} (full Android TV build)`,
      draft: false,
      prerelease: false,
      generate_release_notes: !opts.notes,
    });
  }

  const uploadNames = new Set(assetsToUpload.map((a) => a.name));
  for (const existing of release.assets || []) {
    if (uploadNames.has(existing.name)) {
      console.log(`[release] Deleting previous asset ${existing.name}...`);
      await ghApi('DELETE', `${apiBase}/releases/assets/${existing.id}`, token);
    }
  }

  for (const asset of assetsToUpload) {
    const mb = (asset.buf.length / 1024 / 1024).toFixed(2);
    console.log(`[release] Uploading ${asset.name} (${mb} MB)...`);
    await uploadReleaseAsset(release.upload_url, token, asset.name, asset.buf, asset.contentType);
  }

  console.log(`\n[OK] Published ${tag}: ${release.html_url}`);
}

main().catch((err) => {
  console.error(`[release] ERROR: ${err.message}`);
  process.exit(1);
});
