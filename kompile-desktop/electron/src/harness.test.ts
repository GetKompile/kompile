/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import * as assert from 'node:assert/strict';
import * as fs from 'node:fs';
import * as http from 'node:http';
import * as os from 'node:os';
import * as path from 'node:path';
import test from 'node:test';
import {
  discoverRegisteredWebUrls,
  extractLocalUrlFromLog,
  loadDesktopConfig,
  ManagedHarness,
  resolveLaunchCandidates
} from './harness';

function mkTempDir(): string {
  return fs.mkdtempSync(path.join(os.tmpdir(), 'kompile-desktop-test-'));
}

function makeExec(filePath: string): void {
  fs.mkdirSync(path.dirname(filePath), { recursive: true });
  fs.writeFileSync(filePath, '#!/bin/sh\nexit 0\n', { mode: 0o755 });
  fs.chmodSync(filePath, 0o755);
}

test('auto prefers existing ~/.kompile install before bundled sidecar', () => {
  const home = mkTempDir();
  const bundled = mkTempDir();
  makeExec(path.join(home, 'bin', 'kompile-chat'));
  makeExec(path.join(bundled, 'kompile-chat'));

  const candidates = resolveLaunchCandidates('auto', home, bundled, { PATH: '' });
  assert.ok(candidates.length >= 2);
  assert.equal(candidates[0].mode, 'existing');
  assert.ok(candidates.some((c) => c.mode === 'bundled'));
});

test('auto falls back to bundled sidecar when no existing install exists', () => {
  const home = mkTempDir();
  const bundled = mkTempDir();
  makeExec(path.join(bundled, 'kompile-chat'));
  makeExec(path.join(bundled, 'kompile'));

  const candidates = resolveLaunchCandidates('auto', home, bundled, { PATH: '' });
  assert.ok(candidates.length >= 1);
  assert.equal(candidates[0].mode, 'bundled');
  assert.equal(candidates[0].kind, 'native-chat');
  assert.ok(candidates[0].cliBinary, 'should wire bundled kompile CLI');
});

test('bundled and existing modes strictly scope candidates', () => {
  const home = mkTempDir();
  const bundled = mkTempDir();
  makeExec(path.join(home, 'bin', 'kompile-chat'));
  makeExec(path.join(bundled, 'kompile-chat'));

  const bundledOnly = resolveLaunchCandidates('bundled', home, bundled, { PATH: '' });
  assert.ok(bundledOnly.length > 0);
  assert.ok(bundledOnly.every((c) => c.mode === 'bundled'));

  const existingOnly = resolveLaunchCandidates('existing', mkTempDir(), bundled, { PATH: '' });
  assert.equal(existingOnly.length, 0);
});

test('loadDesktopConfig merges file defaults with CLI flags', () => {
  const home = mkTempDir();
  fs.writeFileSync(
    path.join(home, 'desktop-config.json'),
    JSON.stringify({ attachIfRunning: true, harnessSource: 'existing', allowLan: false })
  );
  const cfg = loadDesktopConfig(
    home,
    ['--isolated', '--allow-lan', '--source=bundled', '--url', 'http://127.0.0.1:9090/'],
    {}
  );
  assert.equal(cfg.attachIfRunning, false);
  assert.equal(cfg.allowLan, true);
  assert.equal(cfg.harnessSource, 'bundled');
  assert.equal(cfg.explicitUrl, 'http://127.0.0.1:9090');
});

test('discoverRegisteredWebUrls sorts newest chat-harness instance first', () => {
  const home = mkTempDir();
  const instDir = path.join(home, 'instances');
  fs.mkdirSync(instDir, { recursive: true });
  fs.writeFileSync(
    path.join(instDir, 'chat-harness-8081-1.json'),
    JSON.stringify({ type: 'chat-harness', port: 8081, pid: 1, startedAt: '2026-12-30T01:00:00Z' })
  );
  fs.writeFileSync(
    path.join(instDir, 'chat-harness-9081-2.json'),
    JSON.stringify({ type: 'chat-harness', port: 9081, pid: 2, startedAt: '2026-12-30T02:00:00Z' })
  );
  fs.writeFileSync(
    path.join(instDir, 'crawl-8082-3.json'),
    JSON.stringify({ type: 'crawl', port: 8082, pid: 3, startedAt: '2026-12-30T03:00:00Z' })
  );

  const urls = discoverRegisteredWebUrls(home);
  assert.equal(urls.length, 2);
  assert.equal(urls[0].url, 'http://127.0.0.1:9081');
  assert.equal(urls[1].url, 'http://127.0.0.1:8081');
});

test('ManagedHarness attaches to a live registered local server without spawning', async () => {
  const server = http.createServer((req, res) => {
    if (req.url === '/api/setup/status') {
      res.writeHead(200, { 'Content-Type': 'application/json' });
      res.end(JSON.stringify({ setupComplete: true }));
      return;
    }
    res.writeHead(404);
    res.end();
  });
  await new Promise<void>((resolve) => server.listen(0, '127.0.0.1', resolve));
  const addr = server.address();
  assert.ok(addr && typeof addr !== 'string');

  const home = mkTempDir();
  const instDir = path.join(home, 'instances');
  fs.mkdirSync(instDir, { recursive: true });
  fs.writeFileSync(
    path.join(instDir, `chat-harness-${addr.port}-42.json`),
    JSON.stringify({
      type: 'chat-harness',
      port: addr.port,
      pid: 42,
      startedAt: '2026-12-30T04:00:00Z'
    })
  );

  try {
    const managed = await ManagedHarness.start({
      shellVersion: '0.1.0',
      kompileHome: home,
      bundledHarnessDir: null,
      config: loadDesktopConfig(home, [], {}),
      startupTimeoutMs: 3000
    });
    assert.equal(managed.ownership, 'external');
    assert.equal(managed.status.mode, 'attached');
    assert.equal(managed.status.url, `http://127.0.0.1:${addr.port}`);
    await managed.shutdown();
  } finally {
    await new Promise<void>((resolve) => server.close(() => resolve()));
  }
});

test('extractLocalUrlFromLog returns latest loopback URL', () => {
  const dir = mkTempDir();
  const log = path.join(dir, 'launch.log');
  fs.writeFileSync(log, 'Booting...\nWeb Harness ready at http://127.0.0.1:41523/#/chat\n');
  assert.equal(extractLocalUrlFromLog(log), 'http://127.0.0.1:41523');
});
