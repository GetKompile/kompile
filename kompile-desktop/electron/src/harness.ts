/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { ChildProcess, spawn } from 'node:child_process';
import * as fs from 'node:fs';
import * as http from 'node:http';
import * as os from 'node:os';
import * as path from 'node:path';

export type HarnessSource = 'auto' | 'existing' | 'bundled';
export type HarnessMode = 'attached' | 'existing' | 'bundled';
export type Ownership = 'external' | 'spawned';

export interface DesktopConfig {
  attachIfRunning: boolean;
  harnessSource: HarnessSource;
  allowLan: boolean;
  keepInTray: boolean;
  globalShortcut: string;
  explicitUrl: string | null;
  kompileHome: string | null;
}

export interface HarnessStatus {
  shell: 'electron';
  shellVersion: string;
  platform: 'macos' | 'windows' | 'linux' | string;
  mode: HarnessMode;
  url: string;
  pid: number | null;
  kompileHome: string;
  executable: string | null;
  attachIfRunning: boolean;
  harnessSource: HarnessSource;
}

export type LaunchCandidate =
  | {
      kind: 'native-chat';
      mode: HarnessMode;
      binary: string;
      installRoot: string;
      cliBinary: string | null;
    }
  | {
      kind: 'jar';
      mode: HarnessMode;
      javaBinary: string;
      jarPath: string;
      installRoot: string;
      cliBinary: string | null;
    }
  | {
      kind: 'cli-web';
      mode: HarnessMode;
      cliBinary: string;
      installRoot: string;
    };

export function defaultDesktopConfig(): DesktopConfig {
  return {
    attachIfRunning: true,
    harnessSource: 'auto',
    allowLan: false,
    keepInTray: true,
    globalShortcut: 'CommandOrControl+Shift+K',
    explicitUrl: null,
    kompileHome: null
  };
}

export function normalizeBaseUrl(raw: string): string {
  return raw.trim().replace(/\/+$/, '');
}

export function parseHarnessSource(raw: string | undefined | null): HarnessSource | null {
  const norm = (raw ?? '').trim().toLowerCase();
  if (norm === 'auto') return 'auto';
  if (norm === 'existing' || norm === 'installed') return 'existing';
  if (norm === 'bundled' || norm === 'sidecar') return 'bundled';
  return null;
}

export function platformName(): 'macos' | 'windows' | 'linux' | string {
  if (process.platform === 'darwin') return 'macos';
  if (process.platform === 'win32') return 'windows';
  if (process.platform === 'linux') return 'linux';
  return process.platform;
}

export function defaultKompileHome(): string {
  return path.join(os.homedir(), '.kompile');
}

export function resolveKompileHome(
  argv: string[],
  env: NodeJS.ProcessEnv = process.env
): string {
  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg.startsWith('--kompile-home=')) {
      const val = arg.slice('--kompile-home='.length).trim();
      if (val) return path.resolve(val);
    } else if (arg === '--kompile-home' && i + 1 < argv.length) {
      const val = argv[i + 1].trim();
      if (val) return path.resolve(val);
    }
  }
  if (env.KOMPILE_HOME && env.KOMPILE_HOME.trim()) {
    return path.resolve(env.KOMPILE_HOME.trim());
  }
  const fallback = defaultKompileHome();
  try {
    const cfgPath = path.join(fallback, 'desktop-config.json');
    if (fs.existsSync(cfgPath)) {
      const parsed = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as { kompileHome?: unknown };
      if (typeof parsed.kompileHome === 'string' && parsed.kompileHome.trim()) {
        const candidate = path.resolve(parsed.kompileHome.trim());
        if (fs.existsSync(candidate) && fs.statSync(candidate).isDirectory()) {
          return candidate;
        }
      }
    }
  } catch {
    // Ignore malformed saved config.
  }
  return fallback;
}

export function saveKompileHomeOverride(configDir: string, chosenHome: string): void {
  fs.mkdirSync(configDir, { recursive: true });
  const cfgPath = path.join(configDir, 'desktop-config.json');
  let existing: Record<string, unknown> = {};
  try {
    if (fs.existsSync(cfgPath)) {
      existing = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as Record<string, unknown>;
    }
  } catch {
    existing = {};
  }
  existing.kompileHome = path.resolve(chosenHome);
  fs.writeFileSync(cfgPath, JSON.stringify(existing, null, 2));
}

export function loadDesktopConfig(
  kompileHome: string,
  argv: string[],
  env: NodeJS.ProcessEnv = process.env
): DesktopConfig {
  const cfg = defaultDesktopConfig();
  const cfgPath = path.join(kompileHome, 'desktop-config.json');
  try {
    if (fs.existsSync(cfgPath)) {
      const parsed = JSON.parse(fs.readFileSync(cfgPath, 'utf8')) as Partial<DesktopConfig>;
      if (typeof parsed.attachIfRunning === 'boolean') cfg.attachIfRunning = parsed.attachIfRunning;
      const src = parseHarnessSource(parsed.harnessSource);
      if (src) cfg.harnessSource = src;
      if (typeof parsed.allowLan === 'boolean') cfg.allowLan = parsed.allowLan;
      if (typeof parsed.keepInTray === 'boolean') cfg.keepInTray = parsed.keepInTray;
      if (typeof parsed.globalShortcut === 'string' && parsed.globalShortcut.trim()) {
        cfg.globalShortcut = parsed.globalShortcut.trim();
      }
      if (typeof parsed.explicitUrl === 'string' && parsed.explicitUrl.trim()) {
        cfg.explicitUrl = normalizeBaseUrl(parsed.explicitUrl);
      }
      if (typeof parsed.kompileHome === 'string' && parsed.kompileHome.trim()) {
        cfg.kompileHome = path.resolve(parsed.kompileHome.trim());
      }
    }
  } catch {
    // Keep defaults on unreadable/invalid user config.
  }

  if (env.KOMPILE_CHAT_URL && env.KOMPILE_CHAT_URL.trim()) {
    cfg.explicitUrl = normalizeBaseUrl(env.KOMPILE_CHAT_URL);
  }
  const envSrc = parseHarnessSource(env.KOMPILE_DESKTOP_SOURCE);
  if (envSrc) {
    cfg.harnessSource = envSrc;
  }

  for (let i = 0; i < argv.length; i++) {
    const arg = argv[i];
    if (arg === '--isolated' || arg === '--no-attach') {
      cfg.attachIfRunning = false;
    } else if (arg === '--allow-lan') {
      cfg.allowLan = true;
    } else if (arg.startsWith('--url=')) {
      const val = arg.slice('--url='.length).trim();
      if (val) cfg.explicitUrl = normalizeBaseUrl(val);
    } else if (arg === '--url' && i + 1 < argv.length) {
      i++;
      if (argv[i].trim()) cfg.explicitUrl = normalizeBaseUrl(argv[i]);
    } else if (arg.startsWith('--source=')) {
      const src = parseHarnessSource(arg.slice('--source='.length));
      if (src) cfg.harnessSource = src;
    } else if (arg === '--source' && i + 1 < argv.length) {
      i++;
      const src = parseHarnessSource(argv[i]);
      if (src) cfg.harnessSource = src;
    }
  }

  return cfg;
}

function exeNames(base: string): string[] {
  if (process.platform === 'win32') {
    return [`${base}.exe`, `${base}.cmd`, `${base}.bat`, base];
  }
  return [base, `${base}.sh`];
}

function isUsableExecutable(filePath: string): boolean {
  try {
    const st = fs.statSync(filePath);
    if (!st.isFile()) return false;
    if (process.platform === 'win32') return true;
    return (st.mode & 0o111) !== 0;
  } catch {
    return false;
  }
}

function findInDir(dir: string, base: string): string | null {
  for (const name of exeNames(base)) {
    const candidate = path.join(dir, name);
    if (isUsableExecutable(candidate)) {
      return candidate;
    }
  }
  return null;
}

function findOnPath(base: string, pathEnv: string | undefined): string | null {
  if (!pathEnv) return null;
  for (const dir of pathEnv.split(path.delimiter)) {
    if (!dir) continue;
    const found = findInDir(dir, base);
    if (found) return found;
  }
  return null;
}

function javaExeName(): string {
  return process.platform === 'win32' ? 'java.exe' : 'java';
}

function usableJavaInHome(jdkHome: string): string | null {
  const candidate = path.join(jdkHome, 'bin', javaExeName());
  return isUsableExecutable(candidate) ? candidate : null;
}

function scanJbangJava(root: string): string | null {
  if (!fs.existsSync(root)) return null;
  for (const rel of [
    'currentjdk',
    path.join('cache', 'jdks', '21'),
    path.join('cache', 'jdks', '24'),
    path.join('cache', 'jdks', '23'),
    path.join('cache', 'jdks', '22'),
    path.join('cache', 'jdks', '17')
  ]) {
    const java = usableJavaInHome(path.join(root, rel));
    if (java) return java;
  }
  const jdksDir = path.join(root, 'cache', 'jdks');
  try {
    if (fs.existsSync(jdksDir)) {
      const dirs = fs
        .readdirSync(jdksDir)
        .sort((a, b) => b.localeCompare(a));
      for (const name of dirs) {
        const java = usableJavaInHome(path.join(jdksDir, name));
        if (java) return java;
      }
    }
  } catch {
    // Ignore unreadable dirs.
  }
  return null;
}

function jdkPreferenceScore(name: string): number {
  const lower = name.toLowerCase();
  if (lower.includes('21')) return 6;
  if (lower.includes('24') || lower.includes('23') || lower.includes('22')) return 5;
  if (lower.includes('17')) return 4;
  if (lower.includes('current') || lower.includes('default')) return 3;
  if (lower.includes('11') || lower.includes('8')) return 1;
  return 2;
}

function scanJdkChildren(parent: string): string | null {
  try {
    if (!fs.existsSync(parent)) return null;
    const entries = fs
      .readdirSync(parent)
      .filter((name) => {
        try {
          return fs.statSync(path.join(parent, name)).isDirectory();
        } catch {
          return false;
        }
      })
      .sort((a, b) => {
        const diff = jdkPreferenceScore(b) - jdkPreferenceScore(a);
        return diff !== 0 ? diff : b.localeCompare(a);
      });
    for (const name of entries) {
      const full = path.join(parent, name);
      const direct = usableJavaInHome(full);
      if (direct) return direct;
      const macHome = usableJavaInHome(path.join(full, 'Contents', 'Home'));
      if (macHome) return macHome;
    }
  } catch {
    // Ignore unreadable dirs.
  }
  return null;
}

/**
 * Resolves a usable Java executable across explicit env vars, Kompile-bundled JREs,
 * JBang/SDKMAN user installs, standard OS JDK directories, and PATH so GUI launches
 * (which lack shell profiles) reliably find Java.
 */
export function resolveJavaBinary(
  installRoot: string | null,
  env: NodeJS.ProcessEnv = process.env,
  allowSystemScan = true
): string | null {
  if (env.KOMPILE_JAVA && isUsableExecutable(env.KOMPILE_JAVA.trim())) {
    return env.KOMPILE_JAVA.trim();
  }
  if (env.JAVA_HOME && env.JAVA_HOME.trim()) {
    const java = usableJavaInHome(env.JAVA_HOME.trim());
    if (java) return java;
  }

  if (installRoot) {
    for (const sub of ['runtime', 'jre', 'jdk']) {
      const java = usableJavaInHome(path.join(installRoot, sub));
      if (java) return java;
    }
    const jbangInInstall = scanJbangJava(path.join(installRoot, 'runtime', 'jbang'));
    if (jbangInInstall) return jbangInInstall;
  }

  if (!allowSystemScan) {
    return findOnPath('java', env.PATH);
  }

  if (env.JBANG_DIR && env.JBANG_DIR.trim()) {
    const java = scanJbangJava(env.JBANG_DIR.trim());
    if (java) return java;
  }
  const home = os.homedir();
  if (home) {
    const userJbang = scanJbangJava(path.join(home, '.jbang'));
    if (userJbang) return userJbang;

    const sdkmanRoot =
      env.SDKMAN_DIR && env.SDKMAN_DIR.trim() ? env.SDKMAN_DIR.trim() : path.join(home, '.sdkman');
    const sdkmanJavaDir = path.join(sdkmanRoot, 'candidates', 'java');
    const sdkCurrent = usableJavaInHome(path.join(sdkmanJavaDir, 'current'));
    if (sdkCurrent) return sdkCurrent;
    const sdkAny = scanJdkChildren(sdkmanJavaDir);
    if (sdkAny) return sdkAny;
  }

  if (process.platform === 'darwin') {
    for (const candidate of [
      '/opt/homebrew/opt/openjdk@21',
      '/opt/homebrew/opt/openjdk@17',
      '/opt/homebrew/opt/openjdk',
      '/usr/local/opt/openjdk@21',
      '/usr/local/opt/openjdk@17',
      '/usr/local/opt/openjdk'
    ]) {
      const java = usableJavaInHome(candidate);
      if (java) return java;
    }
    const sysMac = scanJdkChildren('/Library/Java/JavaVirtualMachines');
    if (sysMac) return sysMac;
    if (home) {
      const userMac = scanJdkChildren(path.join(home, 'Library', 'Java', 'JavaVirtualMachines'));
      if (userMac) return userMac;
    }
  } else if (process.platform === 'linux') {
    for (const parent of ['/usr/lib/jvm', '/opt/java', '/usr/java']) {
      const java = scanJdkChildren(parent);
      if (java) return java;
    }
  } else if (process.platform === 'win32') {
    for (const key of ['ProgramFiles', 'ProgramFiles(x86)']) {
      const base = env[key];
      if (!base) continue;
      for (const vendor of [
        'Eclipse Adoptium',
        'Microsoft',
        'Java',
        'Zulu',
        'Amazon Corretto',
        'BellSoft'
      ]) {
        const java = scanJdkChildren(path.join(base, vendor));
        if (java) return java;
      }
    }
    if (env.LOCALAPPDATA) {
      const root = path.join(env.LOCALAPPDATA, 'Programs');
      for (const vendor of ['Eclipse Adoptium', 'Java']) {
        const java = scanJdkChildren(path.join(root, vendor));
        if (java) return java;
      }
    }
  }

  const fromPath = findOnPath('java', env.PATH);
  if (fromPath) {
    if (process.platform === 'darwin' && fromPath === '/usr/bin/java') {
      return null;
    }
    return fromPath;
  }

  return null;
}

function findComponentJar(root: string, componentId: string): string | null {
  const compDir = path.join(root, 'components', componentId);
  try {
    if (!fs.existsSync(compDir)) return null;
    const versions = fs
      .readdirSync(compDir)
      .filter((name) => {
        try {
          return fs.statSync(path.join(compDir, name)).isDirectory();
        } catch {
          return false;
        }
      })
      .sort((a, b) => b.localeCompare(a));
    for (const ver of versions) {
      const verDir = path.join(compDir, ver);
      const jars = fs
        .readdirSync(verDir)
        .filter((f) => f.startsWith(componentId) && f.endsWith('.jar'))
        .sort((a, b) => b.localeCompare(a));
      if (jars.length > 0) {
        return path.join(verDir, jars[0]);
      }
    }
  } catch {
    // Ignore unreadable component dirs.
  }
  return null;
}

function inferInstallRootFromCli(cliPath: string): string | null {
  try {
    const resolved = fs.realpathSync(cliPath);
    const binDir = path.dirname(resolved);
    if (path.basename(binDir) !== 'bin') return null;
    const root = path.dirname(binDir);
    if (fs.existsSync(path.join(root, 'lib')) || fs.existsSync(path.join(root, 'components'))) {
      return root;
    }
  } catch {
    // Ignore broken symlinks.
  }
  return null;
}

export function resolveLaunchCandidates(
  source: HarnessSource,
  kompileHome: string,
  bundledHarnessDir: string | null,
  env: NodeJS.ProcessEnv = process.env
): LaunchCandidate[] {
  const allowSystemScan = env === process.env;
  const existing = discoverExistingCandidates(kompileHome, env, allowSystemScan);
  const bundled = bundledHarnessDir
    ? discoverBundledCandidates(bundledHarnessDir, env, allowSystemScan)
    : [];

  if (source === 'existing') return existing;
  if (source === 'bundled') return bundled;
  return [...existing, ...bundled];
}

function discoverExistingCandidates(
  kompileHome: string,
  env: NodeJS.ProcessEnv,
  allowSystemScan: boolean
): LaunchCandidate[] {
  const out: LaunchCandidate[] = [];
  const installRoots: string[] = [kompileHome];

  const addRoot = (candidate: string | undefined | null) => {
    if (!candidate || !candidate.trim()) return;
    const resolved = path.resolve(candidate.trim());
    if (!installRoots.includes(resolved) && fs.existsSync(resolved)) {
      installRoots.push(resolved);
    }
  };

  if (allowSystemScan) {
    addRoot(env.KOMPILE_INSTALL_DIR);
    addRoot(env.KOMPILE_DIST_HOME);
  }

  const explicitCli =
    env.KOMPILE_CLI_BINARY && isUsableExecutable(env.KOMPILE_CLI_BINARY)
      ? env.KOMPILE_CLI_BINARY
      : null;
  const pathCli = findOnPath('kompile', env.PATH);
  if (explicitCli) addRoot(inferInstallRootFromCli(explicitCli));
  if (pathCli) addRoot(inferInstallRootFromCli(pathCli));

  const seenNative = new Set<string>();
  const seenJars = new Set<string>();
  const seenCli = new Set<string>();

  for (const root of installRoots) {
    const binDir = path.join(root, 'bin');
    const libDir = path.join(root, 'lib');
    const cliBinary = explicitCli ?? findInDir(binDir, 'kompile') ?? pathCli;

    for (const name of ['kompile-chat-harness', 'kompile-chat']) {
      const binary = findInDir(binDir, name);
      if (binary && !seenNative.has(binary)) {
        seenNative.add(binary);
        out.push({ kind: 'native-chat', mode: 'existing', binary, installRoot: root, cliBinary });
      }
    }
    for (const compId of ['kompile-app-chat-harness', 'kompile-app-chat']) {
      const binary = findInDir(path.join(root, 'components', compId), compId);
      if (binary && !seenNative.has(binary)) {
        seenNative.add(binary);
        out.push({ kind: 'native-chat', mode: 'existing', binary, installRoot: root, cliBinary });
      }
    }

    const jarCandidates: string[] = [];
    for (const jarName of ['kompile-chat-harness.jar', 'kompile-chat.jar']) {
      const p = path.join(libDir, jarName);
      if (fs.existsSync(p)) jarCandidates.push(p);
    }
    for (const compId of ['kompile-app-chat-harness', 'kompile-app-chat']) {
      const p = findComponentJar(root, compId);
      if (p) jarCandidates.push(p);
    }

    if (jarCandidates.length > 0) {
      const javaBinary = resolveJavaBinary(root, env, allowSystemScan);
      if (javaBinary) {
        for (const jarPath of jarCandidates) {
          if (!seenJars.has(jarPath)) {
            seenJars.add(jarPath);
            out.push({
              kind: 'jar',
              mode: 'existing',
              javaBinary,
              jarPath,
              installRoot: root,
              cliBinary
            });
          }
        }
      }
    }

    if (cliBinary && !seenCli.has(cliBinary)) {
      seenCli.add(cliBinary);
      out.push({ kind: 'cli-web', mode: 'existing', cliBinary, installRoot: root });
    }
  }

  return out;
}

function discoverBundledCandidates(
  bundledDir: string,
  env: NodeJS.ProcessEnv,
  allowSystemScan: boolean
): LaunchCandidate[] {
  const out: LaunchCandidate[] = [];
  if (!fs.existsSync(bundledDir)) return out;

  const bundledCli =
    findInDir(bundledDir, 'kompile') ?? findInDir(path.join(bundledDir, 'bin'), 'kompile');

  for (const dir of [bundledDir, path.join(bundledDir, 'bin')]) {
    for (const name of ['kompile-chat-harness', 'kompile-chat']) {
      const binary = findInDir(dir, name);
      if (binary) {
        out.push({
          kind: 'native-chat',
          mode: 'bundled',
          binary,
          installRoot: bundledDir,
          cliBinary: bundledCli
        });
      }
    }
  }

  const jarCandidates = [
    path.join(bundledDir, 'kompile-chat-harness.jar'),
    path.join(bundledDir, 'lib', 'kompile-chat-harness.jar'),
    path.join(bundledDir, 'kompile-chat.jar'),
    path.join(bundledDir, 'lib', 'kompile-chat.jar')
  ];
  const jarPath = jarCandidates.find((p) => fs.existsSync(p));
  if (jarPath) {
    const javaBinary = resolveJavaBinary(bundledDir, env, allowSystemScan);
    if (javaBinary) {
      out.push({
        kind: 'jar',
        mode: 'bundled',
        javaBinary,
        jarPath,
        installRoot: bundledDir,
        cliBinary: bundledCli
      });
    }
  }

  if (bundledCli) {
    out.push({
      kind: 'cli-web',
      mode: 'bundled',
      cliBinary: bundledCli,
      installRoot: bundledDir
    });
  }

  return out;
}

export function discoverRegisteredWebUrls(
  kompileHome: string
): Array<{ url: string; pid: number | null }> {
  const instDir = path.join(kompileHome, 'instances');
  if (!fs.existsSync(instDir)) return [];
  const entries: Array<{ startedAt: string; url: string; pid: number | null }> = [];
  for (const name of fs.readdirSync(instDir)) {
    if (!name.endsWith('.json')) continue;
    try {
      const rec = JSON.parse(fs.readFileSync(path.join(instDir, name), 'utf8')) as {
        type?: string;
        port?: number;
        pid?: number;
        url?: string;
        startedAt?: string;
      };
      const ty = (rec.type ?? '').trim().toLowerCase();
      if (
        ty !== 'chat-harness' &&
        ty !== 'chat' &&
        ty !== 'kompile-app-chat-harness' &&
        ty !== 'kompile-app-chat'
      ) {
        continue;
      }
      const url =
        rec.url && rec.url.trim()
          ? normalizeBaseUrl(rec.url)
          : rec.port && rec.port > 0
            ? `http://127.0.0.1:${rec.port}`
            : null;
      if (!url) continue;
      entries.push({
        startedAt: rec.startedAt ?? '',
        url,
        pid: typeof rec.pid === 'number' && rec.pid > 0 ? rec.pid : null
      });
    } catch {
      // Ignore malformed instance files.
    }
  }
  entries.sort((a, b) => b.startedAt.localeCompare(a.startedAt));
  const seen = new Set<string>();
  const deduped: Array<{ url: string; pid: number | null }> = [];
  for (const item of entries) {
    if (!seen.has(item.url)) {
      seen.add(item.url);
      deduped.push({ url: item.url, pid: item.pid });
    }
  }
  return deduped;
}

export function extractLocalUrlFromLog(logPath: string): string | null {
  try {
    const raw = fs.readFileSync(logPath, 'utf8');
    let last: string | null = null;
    for (const line of raw.split(/\r?\n/)) {
      const urlMatches = line.match(/http:\/\/(?:127\.0\.0\.1|localhost):[0-9]{2,5}/g);
      if (urlMatches && urlMatches.length > 0) {
        last = normalizeBaseUrl(urlMatches[urlMatches.length - 1]);
      }
      const tomcatMatch = line.match(/Tomcat started on port(?:\(s\):)?\s+([0-9]{2,5})\s+\(http\)/);
      if (tomcatMatch) {
        last = `http://127.0.0.1:${tomcatMatch[1]}`;
      }
    }
    return last;
  } catch {
    return null;
  }
}

export function cliWebCommandArgs(workingDir?: string | null): string[] {
  const args = ['chat', '--web', '--web-port', '0'];
  if (workingDir && fs.existsSync(workingDir)) {
    args.push('--working-dir', workingDir);
  }
  return args;
}

function probeSingleUrl(target: URL, timeoutMs: number): Promise<boolean> {
  return new Promise((resolve) => {
    const req = http.get(
      {
        hostname: target.hostname,
        port: target.port || 80,
        path: target.pathname,
        timeout: timeoutMs
      },
      (res) => {
        res.resume();
        resolve(res.statusCode === 200);
      }
    );
    req.on('timeout', () => {
      req.destroy();
      resolve(false);
    });
    req.on('error', () => resolve(false));
  });
}

export async function probeReachableBaseUrl(
  baseUrl: string,
  timeoutMs = 750
): Promise<string | null> {
  let target: URL;
  try {
    target = new URL('/api/setup/status', baseUrl);
  } catch {
    return null;
  }

  // Prefer IPv4 127.0.0.1 first when probing `localhost` so IPv4-only listeners do not stall on ::1.
  if (target.hostname.toLowerCase() === 'localhost') {
    const port = target.port || '80';
    const ipv4Base = `http://127.0.0.1:${port}`;
    if (await probeSingleUrl(new URL('/api/setup/status', ipv4Base), timeoutMs)) {
      return ipv4Base;
    }
  }

  if (await probeSingleUrl(target, timeoutMs)) {
    return normalizeBaseUrl(baseUrl);
  }
  return null;
}

export async function probeSetupStatus(baseUrl: string, timeoutMs = 750): Promise<boolean> {
  return (await probeReachableBaseUrl(baseUrl, timeoutMs)) !== null;
}

function candidateExecutable(c: LaunchCandidate): string {
  if (c.kind === 'native-chat') return c.binary;
  if (c.kind === 'cli-web') return c.cliBinary;
  return c.jarPath;
}

function readTail(logPath: string, maxLines = 10): string {
  try {
    const lines = fs
      .readFileSync(logPath, 'utf8')
      .split(/\r?\n/)
      .filter((l) => l.trim().length > 0);
    return lines.slice(-maxLines).join(' | ');
  } catch {
    return '';
  }
}

function buildChildPath(
  installRoot: string,
  kompileHome: string,
  javaBinary: string | null,
  basePath: string | undefined
): string {
  const entries: string[] = [];
  const pushUnique = (dir: string) => {
    if (dir && fs.existsSync(dir) && !entries.includes(dir)) {
      entries.push(dir);
    }
  };
  pushUnique(path.join(installRoot, 'bin'));
  pushUnique(path.join(kompileHome, 'bin'));
  if (javaBinary) {
    pushUnique(path.dirname(javaBinary));
  }
  if (process.platform === 'darwin') {
    pushUnique('/opt/homebrew/bin');
    pushUnique('/usr/local/bin');
  }
  for (const dir of (basePath ?? '').split(path.delimiter)) {
    if (dir && !entries.includes(dir)) {
      entries.push(dir);
    }
  }
  return entries.join(path.delimiter);
}

function delay(ms: number): Promise<void> {
  return new Promise((resolve) => setTimeout(resolve, ms));
}

export class ManagedHarness {
  public readonly status: HarnessStatus;
  public readonly ownership: Ownership;
  private child: ChildProcess | null;

  private constructor(status: HarnessStatus, ownership: Ownership, child: ChildProcess | null) {
    this.status = status;
    this.ownership = ownership;
    this.child = child;
  }

  static async start(opts: {
    shellVersion: string;
    kompileHome: string;
    bundledHarnessDir: string | null;
    config: DesktopConfig;
    startupTimeoutMs?: number;
  }): Promise<ManagedHarness> {
    const { shellVersion, kompileHome, bundledHarnessDir, config } = opts;
    const timeoutMs = opts.startupTimeoutMs ?? 60_000;

    if (config.explicitUrl) {
      const reachable = await probeReachableBaseUrl(config.explicitUrl, 2000);
      if (!reachable) {
        throw new Error(
          `Configured Kompile Web Harness at ${config.explicitUrl} did not answer GET /api/setup/status.`
        );
      }
      return new ManagedHarness(
        {
          shell: 'electron',
          shellVersion,
          platform: platformName(),
          mode: 'attached',
          url: reachable,
          pid: null,
          kompileHome,
          executable: null,
          attachIfRunning: config.attachIfRunning,
          harnessSource: config.harnessSource
        },
        'external',
        null
      );
    }

    if (config.attachIfRunning) {
      for (const inst of discoverRegisteredWebUrls(kompileHome)) {
        const reachable = await probeReachableBaseUrl(inst.url, 750);
        if (reachable) {
          return new ManagedHarness(
            {
              shell: 'electron',
              shellVersion,
              platform: platformName(),
              mode: 'attached',
              url: reachable,
              pid: inst.pid,
              kompileHome,
              executable: null,
              attachIfRunning: config.attachIfRunning,
              harnessSource: config.harnessSource
            },
            'external',
            null
          );
        }
      }
    }

    const candidates = resolveLaunchCandidates(
      config.harnessSource,
      kompileHome,
      bundledHarnessDir
    );
    if (candidates.length === 0) {
      throw new Error(
        `No Kompile Web Harness found (source=${config.harnessSource}, KOMPILE_HOME=${kompileHome}). ` +
          `Install Kompile CLI ('kompile install kompile-app-chat-harness') or choose your existing .kompile folder.`
      );
    }

    const errors: string[] = [];
    for (const candidate of candidates) {
      try {
        return await ManagedHarness.spawnCandidate(
          shellVersion,
          kompileHome,
          config,
          candidate,
          timeoutMs
        );
      } catch (err) {
        errors.push(`${candidateExecutable(candidate)} -> ${(err as Error).message}`);
      }
    }

    throw new Error(
      `Failed to start Kompile Web Harness (KOMPILE_HOME=${kompileHome}):\n${errors.join('\n')}`
    );
  }

  private static async spawnCandidate(
    shellVersion: string,
    kompileHome: string,
    config: DesktopConfig,
    candidate: LaunchCandidate,
    timeoutMs: number
  ): Promise<ManagedHarness> {
    const logDir = path.join(kompileHome, 'logs');
    const tmpDir = path.join(kompileHome, 'tmp');
    fs.mkdirSync(logDir, { recursive: true });
    fs.mkdirSync(tmpDir, { recursive: true });
    const logPath = path.join(logDir, 'desktop-electron-harness.log');
    const fd = fs.openSync(logPath, 'w');

    const preExisting = new Set(
      discoverRegisteredWebUrls(kompileHome).map((i) => `${i.url}#${i.pid ?? 0}`)
    );

    const resolvedJava =
      candidate.kind === 'jar'
        ? candidate.javaBinary
        : resolveJavaBinary(candidate.installRoot, process.env, true);
    const homeDir = os.homedir();
    const workDir = homeDir && fs.existsSync(homeDir) ? homeDir : kompileHome;

    const bindAddr = config.allowLan ? '0.0.0.0' : '127.0.0.1';
    let cmd: string;
    let args: string[];
    if (candidate.kind === 'native-chat') {
      cmd = candidate.binary;
      args = [`--server.address=${bindAddr}`, '--server.port=0'];
    } else if (candidate.kind === 'jar') {
      cmd = candidate.javaBinary;
      const jvmArgs = [
        `-Dkompile.dist.home=${candidate.installRoot}`,
        `-Dkompile.install.dir=${candidate.installRoot}`,
        `-Djava.io.tmpdir=${tmpDir}`
      ];
      if (path.basename(kompileHome) === '.kompile') {
        const parent = path.dirname(kompileHome);
        if (parent && fs.existsSync(parent) && path.resolve(parent) !== path.resolve(homeDir)) {
          jvmArgs.push(`-Duser.home=${parent}`);
        }
      }
      args = [...jvmArgs, '-jar', candidate.jarPath, `--server.address=${bindAddr}`, '--server.port=0'];
    } else {
      cmd = candidate.cliBinary;
      args = cliWebCommandArgs(workDir);
    }

    const env: NodeJS.ProcessEnv = {
      ...process.env,
      KOMPILE_HOME: kompileHome,
      KOMPILE_DIST_HOME: candidate.installRoot,
      KOMPILE_INSTALL_DIR: candidate.installRoot,
      PATH: buildChildPath(candidate.installRoot, kompileHome, resolvedJava, process.env.PATH)
    };
    if (resolvedJava) {
      if (!env.KOMPILE_JAVA) env.KOMPILE_JAVA = resolvedJava;
      if (!env.JAVA_HOME) env.JAVA_HOME = path.dirname(path.dirname(resolvedJava));
    }
    if (
      (candidate.kind === 'native-chat' || candidate.kind === 'jar') &&
      candidate.cliBinary &&
      !env.KOMPILE_CLI_BINARY
    ) {
      env.KOMPILE_CLI_BINARY = candidate.cliBinary;
    }

    // Node 20+ throws EINVAL when spawning .cmd/.bat directly on Windows without shell:true.
    const needsWinShell =
      process.platform === 'win32' && /\.(cmd|bat)$/i.test(cmd);

    const child = spawn(cmd, args, {
      cwd: workDir,
      env,
      shell: needsWinShell,
      stdio: ['ignore', fd, fd]
    });
    fs.closeSync(fd);

    let exitCode: number | null = null;
    let spawnErr: Error | null = null;
    child.once('error', (err) => {
      spawnErr = err;
    });
    child.once('exit', (code) => {
      exitCode = code ?? -1;
    });

    const isCliLauncher = candidate.kind === 'cli-web';
    const deadline = Date.now() + timeoutMs;
    let cliExitedOkAt: number | null = null;

    while (Date.now() < deadline) {
      if (spawnErr) {
        throw new Error(`spawn error: ${(spawnErr as Error).message}`);
      }
      for (const inst of discoverRegisteredWebUrls(kompileHome)) {
        const isNew = !preExisting.has(`${inst.url}#${inst.pid ?? 0}`);
        if (inst.pid === child.pid || isNew || isCliLauncher) {
          const reachable = await probeReachableBaseUrl(inst.url, 500);
          if (reachable) {
            const ownership: Ownership = isCliLauncher ? 'external' : 'spawned';
            return new ManagedHarness(
              {
                shell: 'electron',
                shellVersion,
                platform: platformName(),
                mode: candidate.mode,
                url: reachable,
                pid: inst.pid ?? child.pid ?? null,
                kompileHome,
                executable: candidateExecutable(candidate),
                attachIfRunning: config.attachIfRunning,
                harnessSource: config.harnessSource
              },
              ownership,
              ownership === 'spawned' ? child : null
            );
          }
        }
      }
      const logUrl = extractLocalUrlFromLog(logPath);
      if (logUrl) {
        const reachable = await probeReachableBaseUrl(logUrl, 500);
        if (reachable) {
          const ownership: Ownership = isCliLauncher ? 'external' : 'spawned';
          return new ManagedHarness(
            {
              shell: 'electron',
              shellVersion,
              platform: platformName(),
              mode: candidate.mode,
              url: reachable,
              pid: child.pid ?? null,
              kompileHome,
              executable: candidateExecutable(candidate),
              attachIfRunning: config.attachIfRunning,
              harnessSource: config.harnessSource
            },
            ownership,
            ownership === 'spawned' ? child : null
          );
        }
      }
      if (exitCode !== null) {
        if (isCliLauncher && exitCode === 0) {
          cliExitedOkAt ??= Date.now();
          if (Date.now() - cliExitedOkAt >= 2000) {
            throw new Error(
              `CLI launcher exited cleanly without a reachable URL (log: ${logPath}): ${readTail(logPath)}`
            );
          }
        } else {
          throw new Error(
            `exited early with code ${exitCode} (log: ${logPath}): ${readTail(logPath)}`
          );
        }
      }
      await delay(250);
    }

    try {
      child.kill('SIGKILL');
    } catch {
      // Ignore already-exited child.
    }
    throw new Error(
      `timed out after ${Math.round(timeoutMs / 1000)}s waiting for /api/setup/status (log: ${logPath}): ${readTail(logPath)}`
    );
  }

  async shutdown(): Promise<void> {
    if (this.ownership !== 'spawned' || !this.child) {
      return;
    }
    const child = this.child;
    this.child = null;
    if (child.exitCode !== null || child.killed) {
      return;
    }
    await new Promise<void>((resolve) => {
      const timer = setTimeout(() => {
        try {
          child.kill('SIGKILL');
        } catch {
          // Ignore.
        }
        resolve();
      }, 5000);
      child.once('exit', () => {
        clearTimeout(timer);
        resolve();
      });
      try {
        child.kill('SIGTERM');
      } catch {
        clearTimeout(timer);
        resolve();
      }
    });
  }
}
