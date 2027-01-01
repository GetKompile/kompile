/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

import { buildKompileDeepLink, buildPublicShareUrl, buildWebChatShareUrl, parseChatReference } from './chat-deep-link';

describe('chat-deep-link', () => {
  it('parses bare chat IDs, web harness URLs, legacy query URLs, and kompile:// deep links', () => {
    expect(parseChatReference('chat-abc-123')).toEqual({ chatId: 'chat-abc-123' });

    expect(parseChatReference('http://workstation.tail883e56.ts.net:8081/#/chat/sess-42')).toEqual({
      chatId: 'sess-42'
    });

    expect(parseChatReference('https://kompile.example/chat/sess-42?peer=spark&source=codex&mode=preview')).toEqual({
      chatId: 'sess-42',
      peer: 'spark',
      source: 'codex',
      mode: 'preview'
    });

    expect(parseChatReference('http://127.0.0.1:8081/#/c/short-9')).toEqual({
      chatId: 'short-9'
    });

    expect(parseChatReference('http://127.0.0.1:8081/#/chat?autoConnect=1&peer=local&source=kompile&sessionId=legacy-77')).toEqual({
      chatId: 'legacy-77',
      peer: 'local',
      source: 'kompile'
    });

    expect(parseChatReference('http://127.0.0.1:8081/#/single-chat/adhoc-5')).toEqual({
      chatId: 'adhoc-5',
      singleChat: true
    });

    expect(parseChatReference('kompile://chat/mobile-1234?peer=dgx-spark&source=claude-code')).toEqual({
      chatId: 'mobile-1234',
      peer: 'dgx-spark',
      source: 'claude-code'
    });

    expect(parseChatReference('kompile://peer/spark/chat/remote-9')).toEqual({
      chatId: 'remote-9',
      peer: 'spark'
    });

    expect(parseChatReference('http://host:8081/share/shr_public_99')).toEqual({
      chatId: 'shr_public_99',
      readOnlyShare: true
    });

    expect(parseChatReference('http://host:8081/#/share/shr_public_99')).toEqual({
      chatId: 'shr_public_99',
      readOnlyShare: true
    });

    expect(parseChatReference('')).toBeNull();
    expect(parseChatReference('../escape')).toBeNull();
  });

  it('builds canonical share URLs and kompile:// deep links', () => {
    expect(buildWebChatShareUrl('http://host:8081/', 'chat-1')).toBe('http://host:8081/#/chat/chat-1');
    expect(buildPublicShareUrl('http://host:8081/', 'shr_abc123')).toBe('http://host:8081/share/shr_abc123');
    expect(buildWebChatShareUrl('http://host:8081', 'chat-1', { peer: 'spark', source: 'codex', mode: 'preview' }))
      .toBe('http://host:8081/#/chat/chat-1?peer=spark&source=codex&mode=preview');
    expect(buildWebChatShareUrl('http://host:8081', 'adhoc-1', { singleChat: true }))
      .toBe('http://host:8081/#/single-chat/adhoc-1');
    expect(buildKompileDeepLink('chat-1')).toBe('kompile://chat/chat-1');
    expect(buildKompileDeepLink('chat-1', { peer: 'spark', source: 'codex' }))
      .toBe('kompile://chat/chat-1?peer=spark&source=codex');
  });
});
