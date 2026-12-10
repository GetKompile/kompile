/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 */

import { buildSplitRows, parseDiffToLines } from './pr-diff-viewer.component';

describe('PrDiffViewerComponent diff parser', () => {
  const sampleDiff = [
    '--- a/src/Main.java',
    '+++ b/src/Main.java',
    '@@ -10,4 +10,5 @@ class Main {',
    '   int a = 1;',
    '-  int b = 2;',
    '+  int b = 42;',
    '+  int c = 99;',
    '   return a + b;'
  ].join('\n');

  it('parses unified diff hunks with accurate old and new line numbers', () => {
    const lines = parseDiffToLines(sampleDiff);
    expect(lines.length).toBe(6);
    expect(lines[0].type).toBe('hunk');
    expect(lines[1]).toEqual(jasmine.objectContaining({ type: 'context', oldLine: 10, newLine: 10, text: '  int a = 1;' }));
    expect(lines[2]).toEqual(jasmine.objectContaining({ type: 'remove', oldLine: 11, newLine: null, text: '  int b = 2;' }));
    expect(lines[3]).toEqual(jasmine.objectContaining({ type: 'add', oldLine: null, newLine: 11, text: '  int b = 42;' }));
    expect(lines[4]).toEqual(jasmine.objectContaining({ type: 'add', oldLine: null, newLine: 12, text: '  int c = 99;' }));
    expect(lines[5]).toEqual(jasmine.objectContaining({ type: 'context', oldLine: 12, newLine: 13, text: '  return a + b;' }));
  });

  it('pairs removed and added blocks into aligned split diff rows', () => {
    const lines = parseDiffToLines(sampleDiff);
    const split = buildSplitRows(lines);
    expect(split.length).toBe(5);
    expect(split[0].isHunk).toBeTrue();
    expect(split[2].left?.type).toBe('remove');
    expect(split[2].right?.type).toBe('add');
    expect(split[3].left).toBeNull();
    expect(split[3].right?.newLine).toBe(12);
  });

  it('falls back to oldString/newString when unifiedDiff is absent', () => {
    const lines = parseDiffToLines(null, 'old line', 'new line');
    expect(lines.some(l => l.type === 'remove' && l.text === 'old line')).toBeTrue();
    expect(lines.some(l => l.type === 'add' && l.text === 'new line')).toBeTrue();
  });
});
