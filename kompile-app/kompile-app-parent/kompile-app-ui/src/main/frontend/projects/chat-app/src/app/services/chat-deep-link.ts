/*
 * Copyright 2026 Kompile Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

export interface ParsedChatReference {
  chatId: string;
  peer?: string;
  source?: string;
  workingDirectory?: string;
  title?: string;
  mode?: string;
  singleChat?: boolean;
  readOnlyShare?: boolean;
}

const SAFE_CHAT_ID_RE = /^[A-Za-z0-9._:@-]+$/;

/**
 * Parses a chat ID, Web Harness URL (hash or path routed), or native {@code kompile://} deep link
 * into a normalized launch target.
 */
export function parseChatReference(raw: string | null | undefined): ParsedChatReference | null {
  if (!raw) return null;
  const trimmed = raw.trim();
  if (!trimmed) return null;

  // 1. Native deep link: kompile://chat/<id>[?peer=...&source=...], kompile://c/<id>, kompile://chat?sessionId=<id>
  if (/^kompile:\/\//i.test(trimmed)) {
    const withoutScheme = trimmed.replace(/^kompile:\/\//i, '');
    return parsePathAndQuery(withoutScheme);
  }

  // 2. HTTP(S) Web Harness URL (hash-routed or direct path)
  if (/^https?:\/\//i.test(trimmed)) {
    try {
      const parsed = new URL(trimmed);
      const hash = (parsed.hash || '').replace(/^#\/?/, '');
      if (hash) {
        const fromHash = parsePathAndQuery(hash);
        if (fromHash) return fromHash;
      }
      const pathAndQuery = parsed.pathname.replace(/^\/+/, '') + (parsed.search || '');
      return parsePathAndQuery(pathAndQuery);
    } catch {
      return null;
    }
  }

  // 3. Relative route path like /#/chat/<id>, #/chat/<id>, /chat/<id>, /c/<id>
  if (trimmed.startsWith('#') || trimmed.startsWith('/')) {
    const normalized = trimmed.replace(/^\/?#?\/+/, '');
    return parsePathAndQuery(normalized);
  }

  // 4. Bare chat ID
  if (SAFE_CHAT_ID_RE.test(trimmed) && !trimmed.includes('..')) {
    return { chatId: trimmed };
  }
  return null;
}

function parsePathAndQuery(pathAndQuery: string): ParsedChatReference | null {
  const qIdx = pathAndQuery.indexOf('?');
  const pathPart = (qIdx >= 0 ? pathAndQuery.slice(0, qIdx) : pathAndQuery).replace(/^\/+|\/+$/g, '');
  const queryPart = qIdx >= 0 ? pathAndQuery.slice(qIdx + 1) : '';
  const query = new URLSearchParams(queryPart);
  const segments = pathPart.split('/').filter(Boolean).map(seg => safeDecode(seg));

  let chatId = '';
  let peer = cleanParam(query.get('peer'));
  let source = cleanParam(query.get('source'));
  const workingDirectory = cleanParam(query.get('workingDirectory'));
  const title = cleanParam(query.get('title'));
  const mode = cleanParam(query.get('mode'));
  let singleChat = false;
  let readOnlyShare = false;

  if (segments.length >= 2 && (segments[0] === 'chat' || segments[0] === 'c')) {
    chatId = segments[1];
  } else if (segments.length >= 2 && segments[0] === 'share') {
    chatId = segments[1];
    readOnlyShare = true;
  } else if (segments.length >= 2 && segments[0] === 'single-chat') {
    chatId = segments[1];
    singleChat = true;
  } else if (segments.length >= 4 && segments[0] === 'peer' && (segments[2] === 'chat' || segments[2] === 'c')) {
    peer = peer || cleanParam(segments[1]);
    chatId = segments[3];
  } else if (segments.length >= 1 && (segments[0] === 'chat' || segments[0] === 'c' || segments[0] === 'single-chat')) {
    chatId = cleanParam(query.get('chatId')) || cleanParam(query.get('sessionId')) || '';
    singleChat = segments[0] === 'single-chat';
  } else {
    chatId = cleanParam(query.get('chatId')) || cleanParam(query.get('sessionId')) || '';
  }

  chatId = chatId.trim();
  if (!chatId || !SAFE_CHAT_ID_RE.test(chatId) || chatId.includes('..')) {
    return null;
  }

  const result: ParsedChatReference = { chatId };
  if (peer) result.peer = peer;
  if (source) result.source = source.toLowerCase();
  if (workingDirectory) result.workingDirectory = workingDirectory;
  if (title) result.title = title;
  if (mode) result.mode = mode.toLowerCase();
  if (singleChat) result.singleChat = true;
  if (readOnlyShare) result.readOnlyShare = true;
  return result;
}

export function buildPublicShareUrl(origin: string, shareId: string): string {
  const cleanOrigin = (origin || '').replace(/\/+$/, '');
  const cleanId = (shareId || '').trim();
  return `${cleanOrigin}/share/${encodeURIComponent(cleanId)}`;
}

export function buildWebChatShareUrl(
  origin: string,
  chatId: string,
  opts?: { peer?: string | null; source?: string | null; mode?: string | null; singleChat?: boolean }
): string {
  const cleanOrigin = (origin || '').replace(/\/+$/, '');
  const cleanId = (chatId || '').trim();
  const baseRoute = opts?.singleChat ? '/#/single-chat/' : '/#/chat/';
  const params = new URLSearchParams();
  const peer = cleanParam(opts?.peer);
  const source = cleanParam(opts?.source);
  const mode = cleanParam(opts?.mode);
  if (peer && peer.toLowerCase() !== 'local') params.set('peer', peer);
  if (source && source.toLowerCase() !== 'kompile') params.set('source', source.toLowerCase());
  if (mode) params.set('mode', mode.toLowerCase());
  const qs = params.toString();
  return `${cleanOrigin}${baseRoute}${encodeURIComponent(cleanId)}${qs ? '?' + qs : ''}`;
}

export function buildKompileDeepLink(
  chatId: string,
  opts?: { peer?: string | null; source?: string | null }
): string {
  const cleanId = (chatId || '').trim();
  const params = new URLSearchParams();
  const peer = cleanParam(opts?.peer);
  const source = cleanParam(opts?.source);
  if (peer && peer.toLowerCase() !== 'local') params.set('peer', peer);
  if (source && source.toLowerCase() !== 'kompile') params.set('source', source.toLowerCase());
  const qs = params.toString();
  return `kompile://chat/${encodeURIComponent(cleanId)}${qs ? '?' + qs : ''}`;
}

function cleanParam(value: string | null | undefined): string | undefined {
  if (!value) return undefined;
  const trimmed = value.trim();
  return trimmed ? trimmed : undefined;
}

function safeDecode(segment: string): string {
  try {
    return decodeURIComponent(segment);
  } catch {
    return segment;
  }
}
