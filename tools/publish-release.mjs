#!/usr/bin/env node
/**
 * Interactive & CLI release publisher for `serg-2005/SergPlayer-android`.
 *
 * When launched without CLI arguments (e.g. via `!Github_release-full.bat`),
 * displays an interactive menu to choose version bump, build mode (full Rust+APK,
 * Android APK only, or reuse existing `dist/` APKs), clean source sync, and release notes.
 *
 * CLI flags (optional, skips menu):
 *   node tools/publish-release.mjs [--bump] [--skip-build] [--android-only] [--skip-sync] [--notes "..."]
 */
import crypto from 'node:crypto';
import fs from 'node:fs';
import path from 'node:path';
import readline from 'node:readline/promises';
import { stdin as input, stdout as output } from 'node:process';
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
    interactive: argv.length === 0,
    bump: false,
    customVersion: '',
    buildMode: 'full', // 'full' | 'android' | 'skip'
    skipSync: false,
    notes: '',
  };
  for (let i = 0; i < argv.length; i += 1) {
    const a = argv[i];
    if (a === '--bump') opts.bump = true;
    else if (a === '--skip-build') opts.buildMode = 'skip';
    else if (a === '--android-only') opts.buildMode = 'android';
    else if (a === '--skip-sync') opts.skipSync = true;
    else if (a === '--notes' && argv[i + 1]) opts.notes = argv[++i];
  }
  return opts;
}

function runChecked(cmd, args, cwd = ROOT, extraEnv = {}) {
  const res = spawnSync(cmd, args, {
    cwd,
    shell: true,
    stdio: 'inherit',
    env: { ...process.env, ...extraEnv },
  });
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

function nextPatchVersion(cur) {
  const parts = cur.split('.').map(Number);
  if (parts.length !== 3 || parts.some(Number.isNaN)) {
    throw new Error(`Unexpected version format: ${cur}`);
  }
  return `${parts[0]}.${parts[1]}.${parts[2] + 1}`;
}

function applyVersion(newVer) {
  if (!/^\d+\.\d+\.\d+$/.test(newVer)) {
    throw new Error(`Некорректный формат версии: ${newVer} (нужно X.Y.Z)`);
  }
  const cur = readCurrentVersion();
  const parts = newVer.split('.').map(Number);
  const nextCode = parts[0] * 10000 + parts[1] * 100 + parts[2];

  let gradleRaw = fs.readFileSync(GRADLE_FILE, 'utf8');
  gradleRaw = gradleRaw.replace(/(versionCode\s*=\s*)\d+/, `$1${nextCode}`);
  gradleRaw = gradleRaw.replace(/(versionName\s*=\s*")[^"]+(")/, `$1${newVer}$2`);
  fs.writeFileSync(GRADLE_FILE, gradleRaw, 'utf8');

  let cargoRaw = fs.readFileSync(CARGO_FILE, 'utf8');
  cargoRaw = cargoRaw.replace(/^(version\s*=\s*")[^"]+(")/m, `$1${newVer}$2`);
  fs.writeFileSync(CARGO_FILE, cargoRaw, 'utf8');

  console.log(`[release] Версия обновлена: ${cur} -> ${newVer} (versionCode=${nextCode})`);
  return newVer;
}

async function promptInteractiveOptions() {
  const curVer = readCurrentVersion();
  const nextVer = nextPatchVersion(curVer);
  const rl = readline.createInterface({ input, output });
  try {
    console.log('');
    console.log('==================================================================');
    console.log(`  Публикация релиза sergPlayer  |  Текущая версия: ${curVer}`);
    console.log(`  Репозиторий: https://github.com/${REPO}`);
    console.log('==================================================================');
    console.log('');
    console.log('Шаг 1. Версия релиза:');
    console.log(`  1 - Увеличить версию +1 (${curVer} -> ${nextVer})`);
    console.log('  2 - Указать свой номер версии (X.Y.Z)');
    console.log(`  3 - Оставить текущую версию (${curVer})`);
    console.log('  0 - Выход');

    let bump = false;
    let customVersion = '';
    while (true) {
      const ans = (await rl.question('\nВыберите действие [1/2/3/0]: ')).trim();
      if (ans === '0') process.exit(0);
      if (ans === '1') {
        bump = true;
        break;
      }
      if (ans === '2') {
        const v = (await rl.question('Введите версию (формат X.Y.Z, например 5.1.0): ')).trim();
        if (/^\d+\.\d+\.\d+$/.test(v)) {
          customVersion = v;
          break;
        }
        console.log('[WARN] Некорректный формат. Пример: 5.1.0');
        continue;
      }
      if (ans === '3') break;
      console.log('[WARN] Введите 1, 2, 3 или 0.');
    }

    console.log('');
    console.log('Шаг 2. Режим сборки и публикации:');
    console.log('  1 - Полный цикл: sync clean -> сборка Rust + APK (--full) -> релиз на GitHub');
    console.log('  2 - Быстрый: sync clean -> сборка только Android APK (без Rust) -> релиз на GitHub');
    console.log('  3 - Только загрузка готовых APK из dist\\ -> релиз на GitHub (без сборки и sync)');
    console.log('  4 - Sync clean + загрузка готовых APK из dist\\ -> релиз на GitHub (без сборки)');
    console.log('  0 - Выход');

    let buildMode = 'full';
    let skipSync = false;
    while (true) {
      const ans = (await rl.question('\nВыберите режим [1/2/3/4/0]: ')).trim();
      if (ans === '0') process.exit(0);
      if (ans === '1') {
        buildMode = 'full';
        skipSync = false;
        break;
      }
      if (ans === '2') {
        buildMode = 'android';
        skipSync = false;
        break;
      }
      if (ans === '3') {
        buildMode = 'skip';
        skipSync = true;
        break;
      }
      if (ans === '4') {
        buildMode = 'skip';
        skipSync = false;
        break;
      }
      console.log('[WARN] Введите 1, 2, 3, 4 или 0.');
    }

    const notes = (await rl.question('\nШаг 3. Описание релиза (Enter — сгенерировать автоматически): ')).trim();

    return {
      interactive: true,
      bump,
      customVersion,
      buildMode,
      skipSync,
      notes,
    };
  } finally {
    rl.close();
  }
}

function buildAndroidApkOnly() {
  const androidDir = path.join(ROOT, 'android');
  const distDir = path.join(ROOT, 'dist');
  const relDir = path.join(androidDir, 'app', 'build', 'outputs', 'apk', 'release');
  runChecked('gradlew.bat', ['assembleRelease', '--no-daemon'], androidDir, {
    JAVA_HOME: 'D:\\Android\\jdk-17',
    ANDROID_HOME: 'D:\\Android\\Sdk',
    ANDROID_SDK_ROOT: 'D:\\Android\\Sdk',
  });
  fs.mkdirSync(distDir, { recursive: true });
  for (const name of fs.readdirSync(relDir)) {
    if (name.endsWith('.apk')) {
      fs.copyFileSync(path.join(relDir, name), path.join(distDir, name));
    }
  }
  const adbApkDir = path.join(distDir, 'ADB_APK');
  const arm32 = path.join(distDir, 'app-armeabi-v7a-release.apk');
  if (fs.existsSync(adbApkDir) && fs.existsSync(arm32)) {
    fs.copyFileSync(arm32, path.join(adbApkDir, 'app-armeabi-v7a-release.apk'));
  }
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
    payload =
      contentType === 'application/json' && !Buffer.isBuffer(body) && typeof body !== 'string'
        ? JSON.stringify(body)
        : body;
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
  let opts = parseArgs(process.argv.slice(2));
  if (opts.interactive) {
    opts = await promptInteractiveOptions();
  }

  let version = readCurrentVersion();
  if (opts.customVersion) {
    version = applyVersion(opts.customVersion);
  } else if (opts.bump) {
    version = applyVersion(nextPatchVersion(version));
  }
  const tag = `v${version}`;

  if (!opts.skipSync) {
    const syncBat = path.join(ROOT, '!Github_SergPlayer-sync-clean.bat');
    if (fs.existsSync(syncBat)) {
      console.log(`[release] Syncing clean source to GitHub main (${path.basename(syncBat)})...`);
      runChecked('cmd.exe', ['/c', `"${syncBat}"`, '--no-pause', `Release ${tag}`]);
    }
  }

  if (opts.buildMode === 'full') {
    console.log('[release] Building --full Rust core + Android APKs...');
    runChecked('cmd.exe', ['/c', `"${path.join(ROOT, 'build-all.bat')}"`, '--full']);
  } else if (opts.buildMode === 'android') {
    console.log('[release] Building Android Release APKs only (reusing existing jniLibs)...');
    buildAndroidApkOnly();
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
    const releaseName = `sergPlayer-${version}-${item.abi}.apk`;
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
      name: `sergPlayer ${tag}`,
      body: opts.notes || `sergPlayer ${tag} (Android / Android TV)`,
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
