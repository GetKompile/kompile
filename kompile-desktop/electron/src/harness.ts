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
      cliBinary: string | null;
    }
  | {
      kind: 'cli-web';
      mode: HarnessMode;
      cliBinary: string;
    }
  | {
      kind: 'jar';
      mode: HarnessMode;
      javaBinary: string;
      jarPath: string;
      cliBinary: string | null;
    };

export function defaultDesktopConfig(): DesktopConfig {
  return {
    attachIfRunning: true,
    harnessSource: 'auto',
    allowLan: false,
    keepInTray: true,
    globalShortcut: 'CommandOrControl+Shift+K',
    explicitUrl: null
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
  return path.join(os.homedir(), '.kompile');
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

function exeNames(base: string, isWin = process.platform === 'win32'): string[] {
  return isWin ? [`${base}.exe`, `${base}.cmd`, `${base}.bat`, base] : [base, `${base}.sh`];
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

export function resolveLaunchCandidates(
  source: HarnessSource,
  kompileHome: string,
  bundledHarnessDir: string | null,
  env: NodeJS.ProcessEnv = process.env
): LaunchCandidate[] {
  const existing = discoverExistingCandidates(kompileHome, env);
  const bundled = bundledHarnessDir ? discoverBundledCandidates(bundledHarnessDir, env) : [];
  if (source === 'existing') return existing;
  if (source === 'bundled') return bundled;
  return [...existing, ...bundled];
}

function discoverExistingCandidates(
  kompileHome: string,
  env: NodeJS.ProcessEnv
): LaunchCandidate[] {
  const out: LaunchCandidate[] = [];
  const binDir = path.join(kompileHome, 'bin');
  const libDir = path.join(kompileHome, 'lib');
  const pathEnv = env.PATH;

  const explicitCli = env.KOMPILE_CLI_BINARY && isUsableExecutable(env.KOMPILE_CLI_BINARY)
    ? env.KOMPILE_CLI_BINARY
    : null;
  const cliBinary = explicitCli ?? findInDir(binDir, 'kompile') ?? findOnPath('kompile', pathEnv);

  for (const name of ['kompile-chat', 'kompile-chat-harness']) {
    const binary = findInDir(binDir, name);
    if (binary) {
      out.push({ kind: 'native-chat', mode: 'existing', binary, cliBinary });
    }
  }

  const chatHarnessJar = path.join(libDir, 'kompile-chat-harness.jar');
  const fullChatJar = path.join(libDir, 'kompile-chat.jar');
  const hasJar = fs.existsSync(chatHarnessJar) || fs.existsSync(fullChatJar);

  if (cliBinary && (hasJar || out.length === 0)) {
    out.push({ kind: 'cli-web', mode: 'existing', cliBinary });
  }

  if (hasJar) {
    const javaBinary = findOnPath('java', pathEnv);
    if (javaBinary) {
      out.push({
        kind: 'jar',
        mode: 'existing',
        javaBinary,
        jarPath: fs.existsSync(chatHarnessJar) ? chatHarnessJar : fullChatJar,
        cliBinary
      });
    }
  }

  return out;
}

function discoverBundledCandidates(
  bundledDir: string,
  env: NodeJS.ProcessEnv
): LaunchCandidate[] {
  const out: LaunchCandidate[] = [];
  if (!fs.existsSync(bundledDir)) return out;

  const bundledCli =
    findInDir(bundledDir, 'kompile') ?? findInDir(path.join(bundledDir, 'bin'), 'kompile');

  for (const dir of [bundledDir, path.join(bundledDir, 'bin')]) {
    for (const name of ['kompile-chat', 'kompile-chat-harness']) {
      const binary = findInDir(dir, name);
      if (binary) {
        out.push({ kind: 'native-chat', mode: 'bundled', binary, cliBinary: bundledCli });
      }
    }
  }

  if (bundledCli) {
    out.push({ kind: 'cli-web', mode: 'bundled', cliBinary: bundledCli });
  }

  const jarCandidates = [
    path.join(bundledDir, 'kompile-chat-harness.jar'),
    path.join(bundledDir, 'lib', 'kompile-chat-harness.jar'),
    path.join(bundledDir, 'kompile-chat.jar'),
    path.join(bundledDir, 'lib', 'kompile-chat.jar')
  ];
  const jarPath = jarCandidates.find((p) => fs.existsSync(p));
  if (jarPath) {
    const javaBinary =
      findInDir(path.join(bundledDir, 'jre', 'bin'), 'java') ?? findOnPath('java', env.PATH);
    if (javaBinary) {
      out.push({ kind: 'jar', mode: 'bundled', javaBinary, jarPath, cliBinary: bundledCli });
    }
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
      if (ty !== 'chat-harness' && ty !== 'chat' && ty !== 'kompile-app-chat-harness') continue;
      const url = rec.url && rec.url.trim()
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
  return entries.map(({ url, pid }) => ({ url, pid }));
}

export function extractLocalUrlFromLog(logPath: string): string | null {
  try {
    const raw = fs.readFileSync(logPath, 'utf8');
    const matches = raw.match(/http:\/\/(?:127\.0\.0\.1|localhost):[0-9]{2,5}/g);
    if (!matches || matches.length === 0) return null;
    return normalizeBaseUrl(matches[matches.length - 1]);
  } catch {
    return null;
  }
}

export function probeSetupStatus(baseUrl: string, timeoutMs = 750): Promise<boolean> {
  return new Promise((resolve) => {
    let target: URL;
    try {
      target = new URL('/api/setup/status', baseUrl);
    } catch {
      resolve(false);
      return;
    }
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
    const timeoutMs = opts.startupTimeoutMs ?? 30_000;

    if (config.explicitUrl) {
      const ok = await probeSetupStatus(config.explicitUrl, 2000);
      if (!ok) {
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
          url: normalizeBaseUrl(config.explicitUrl),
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
        if (await probeSetupStatus(inst.url, 750)) {
          return new ManagedHarness(
            {
              shell: 'electron',
              shellVersion,
              platform: platformName(),
              mode: 'attached',
              url: inst.url,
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
          `Install Kompile CLI ('kompile install chat-harness') or use a bundled desktop build.`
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

    throw new Error(`Failed to start Kompile Web Harness:\n${errors.join('\n')}`);
  }

  private static async spawnCandidate(
    shellVersion: string,
    kompileHome: string,
    config: DesktopConfig,
    candidate: LaunchCandidate,
    timeoutMs: number
  ): Promise<ManagedHarness> {
    const logDir = path.join(kompileHome, 'logs');
    fs.mkdirSync(logDir, { recursive: true });
    const logPath = path.join(logDir, 'desktop-electron-harness.log');
    const fd = fs.openSync(logPath, 'w');

    const bindAddr = config.allowLan ? '0.0.0.0' : '127.0.0.1';
    let cmd: string;
    let args: string[];
    if (candidate.kind === 'native-chat') {
      cmd = candidate.binary;
      args = [`--server.address=${bindAddr}`, '--server.port=0'];
    } else if (candidate.kind === 'cli-web') {
      cmd = candidate.cliBinary;
      args = ['chat', '--web', '--web-port', '0'];
      if (!config.allowLan) {
        args.push('--web-host', '127.0.0.1');
      }
    } else {
      cmd = candidate.javaBinary;
      args = ['-jar', candidate.jarPath, `--server.address=${bindAddr}`, '--server.port=0'];
    }

    const env: NodeJS.ProcessEnv = { ...process.env, KOMPILE_HOME: kompileHome };
    if (
      (candidate.kind === 'native-chat' || candidate.kind === 'jar') &&
      candidate.cliBinary &&
      !env.KOMPILE_CLI_BINARY
    ) {
      env.KOMPILE_CLI_BINARY = candidate.cliBinary;
    }

    const child = spawn(cmd, args, {
      env,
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

    const deadline = Date.now() + timeoutMs;
    while (Date.now() < deadline) {
      if (spawnErr) {
        throw new Error(`spawn error: ${(spawnErr as Error).message}`);
      }
      for (const inst of discoverRegisteredWebUrls(kompileHome)) {
        if (
          (inst.pid === child.pid || candidate.kind === 'cli-web') &&
          (await probeSetupStatus(inst.url, 500))
        ) {
          return new ManagedHarness(
            {
              shell: 'electron',
              shellVersion,
              platform: platformName(),
              mode: candidate.mode,
              url: inst.url,
              pid: inst.pid ?? child.pid ?? null,
              kompileHome,
              executable: candidateExecutable(candidate),
              attachIfRunning: config.attachIfRunning,
              harnessSource: config.harnessSource
            },
            'spawned',
            child
          );
        }
      }
      const logUrl = extractLocalUrlFromLog(logPath);
      if (logUrl && (await probeSetupStatus(logUrl, 500))) {
        return new ManagedHarness(
          {
            shell: 'electron',
            shellVersion,
            platform: platformName(),
            mode: candidate.mode,
            url: logUrl,
            pid: child.pid ?? null,
            kompileHome,
            executable: candidateExecutable(candidate),
            attachIfRunning: config.attachIfRunning,
            harnessSource: config.harnessSource
          },
          'spawned',
          child
        );
      }
      if (exitCode !== null) {
        throw new Error(`exited early with code ${exitCode}: ${readTail(logPath)}`);
      }
      await delay(250);
    }

    try {
      child.kill('SIGKILL');
    } catch {
      // Ignore already-exited child.
    }
    throw new Error(
      `timed out after ${Math.round(timeoutMs / 1000)}s waiting for /api/setup/status (${readTail(logPath)})`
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
